package com.soliscode.webui.plugin.sql;

import java.lang.System.Logger.Level;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.QueryCursor;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A JDBC data-source plugin (plugin-spi.md). SUBSCRIBE polls the table's query on the host scheduler and
 * diffs the keyed result against the previous poll (new/changed → onRecord, gone → onDelete); snapshot
 * runs the same query once; QUERY runs a metadata-defined paged query; COMMAND runs a metadata-defined
 * parameterized statement. The table's SELECT comes from {@code TableSpec.sourceOptions["query"]};
 * named queries/commands come from config keys {@code query.<ref>} / {@code command.<id>} with
 * {@code :name} placeholders bound from the request parameters.
 *
 * <p>Connection handling is a connection per operation (and per poll) via {@link DriverManager} — simple
 * and correct for the MVP; pooling is a later optimization. Snapshot/QUERY filter push-down (translating
 * {@link com.soliscode.webui.datasource.spi.FilterExpr} to SQL) is also a later optimization: today the
 * snapshot filter is evaluated locally, before {@code maxRows}.
 */
public final class SqlPlugin implements DataSourcePlugin {

    private static final System.Logger LOG = System.getLogger(SqlPlugin.class.getName());

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<ScheduledHandle> active = ConcurrentHashMap.newKeySet();
    private PluginContext ctx;
    private String jdbcUrl;
    private String username;
    private String password;
    private long pollIntervalMs;

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("soliscode.sql", Version.of(0, 1, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE, Capability.QUERY, Capability.COMMAND));
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.jdbcUrl = context.config().getString("jdbcUrl").orElseThrow(
                () -> new IllegalStateException("sql plugin requires 'jdbcUrl'"));
        this.username = context.config().getString("username", "");
        this.password = context.config().getString("password", "");
        this.pollIntervalMs = context.config().getLong("pollIntervalMs", 500);
    }

    @Override
    public void start() {
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        active.forEach(ScheduledHandle::cancel);
        active.clear();
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(jdbcUrl, username, password);
    }

    private static String requireQuery(final TableSpec table) {
        final String query = table.sourceOptions().get("query");
        if (query == null || query.isBlank()) {
            throw new IllegalStateException("table '" + table.tableId() + "' has no sourceOptions[query]");
        }
        return query;
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        final String query = requireQuery(table);
        final Map<RecordKey, FieldMap> lastRows = new LinkedHashMap<>();
        final AtomicBoolean polling = new AtomicBoolean();
        final ScheduledHandle handle = ctx.scheduler().scheduleAtFixedRate(() -> {
            if (!polling.compareAndSet(false, true)) {
                return;   // skip if the previous poll is still running (preserves per-key order)
            }
            try {
                pollAndDiff(query, table.keyColumns(), listener, lastRows);
                health.set(HealthStatus.up());
            } catch (final SQLException e) {
                LOG.log(Level.WARNING, () -> "sql poll failed for table " + table.tableId() + ": " + e.getMessage());
            } finally {
                polling.set(false);
            }
        }, Duration.ZERO, Duration.ofMillis(pollIntervalMs));
        active.add(handle);
        return () -> {
            handle.cancel();
            active.remove(handle);
        };
    }

    private void pollAndDiff(final String query, final List<String> keyColumns,
            final SubscriptionListener listener, final Map<RecordKey, FieldMap> lastRows) throws SQLException {
        final Map<RecordKey, FieldMap> current = new LinkedHashMap<>();
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(query);
                ResultSet rs = statement.executeQuery()) {
            final ResultSetMetaData meta = rs.getMetaData();
            while (rs.next()) {
                current.put(recordKey(rs, keyColumns), rowToFieldMap(rs, meta));
            }
        }
        current.forEach((key, row) -> {
            final FieldMap previous = lastRows.get(key);
            if (!row.equals(previous)) {
                listener.onRecord(key, row);   // new or changed
            }
        });
        for (final RecordKey key : lastRows.keySet()) {
            if (!current.containsKey(key)) {
                listener.onDelete(key);
            }
        }
        lastRows.clear();
        lastRows.putAll(current);
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final String query = requireQuery(table);
        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        boolean truncated = false;
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(query);
                ResultSet rs = statement.executeQuery()) {
            final ResultSetMetaData meta = rs.getMetaData();
            while (rs.next()) {
                final FieldMap row = rowToFieldMap(rs, meta);
                if (request.filter().isPresent() && !request.filter().get().evaluate(row)) {
                    continue;   // filter is applied before maxRows
                }
                if (rows.size() >= request.maxRows()) {
                    truncated = true;
                    break;
                }
                rows.add(Map.entry(recordKey(rs, table.keyColumns()), row));
            }
        } catch (final SQLException e) {
            throw new IllegalStateException("sql snapshot failed for table " + table.tableId(), e);
        }
        final boolean wasTruncated = truncated;
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return rows.iterator();
            }

            @Override
            public boolean truncated() {
                return wasTruncated;
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public QueryCursor query(final QuerySpec spec) {
        final String configured = ctx.config().getString("query." + spec.queryRef()).orElseThrow(
                () -> new IllegalStateException("no configured query 'query." + spec.queryRef() + "'"));
        final BoundSql bound = bindNames(configured);
        try {
            final Connection connection = connect();
            final PreparedStatement statement = connection.prepareStatement(bound.sql());
            applyParams(statement, bound.params(), spec.params());
            final ResultSet rs = statement.executeQuery();
            return new SqlQueryCursor(connection, statement, rs, spec.pageSize());
        } catch (final SQLException e) {
            throw new IllegalStateException("sql query '" + spec.queryRef() + "' failed", e);
        }
    }

    @Override
    public void execute(final CommandRequest command, final CommandCallback callback) {
        final String configured = ctx.config().getString("command." + command.commandId()).orElse(null);
        if (configured == null) {
            callback.reject("NO_SUCH_COMMAND", "no configured command 'command." + command.commandId() + "'",
                    List.of());
            return;
        }
        final BoundSql bound = bindNames(configured);
        callback.ack();
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(bound.sql())) {
            applyParams(statement, bound.params(), command.params());
            final int affected = statement.executeUpdate();
            callback.result(FieldMap.builder().int64("rowsAffected", affected).build());
        } catch (final SQLException e) {
            callback.reject("SQL_ERROR", e.getMessage(), List.of());
        }
    }

    // --- JDBC ↔ FieldMap mapping ---------------------------------------------------------------------

    private static RecordKey recordKey(final ResultSet rs, final List<String> keyColumns) throws SQLException {
        if (keyColumns.size() == 1) {
            return RecordKey.of(String.valueOf(rs.getObject(keyColumns.get(0))));
        }
        final StringBuilder key = new StringBuilder();
        for (final String column : keyColumns) {
            key.append(String.valueOf(rs.getObject(column))).append((char) 0x01);
        }
        return RecordKey.of(key.toString());
    }

    static FieldMap rowToFieldMap(final ResultSet rs, final ResultSetMetaData meta) throws SQLException {
        final FieldMap.Builder builder = FieldMap.builder();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            final String column = meta.getColumnLabel(i);
            switch (fieldType(meta.getColumnType(i))) {
                case INT64 -> {
                    final long value = rs.getLong(i);
                    if (!rs.wasNull()) {
                        builder.int64(column, value);
                    }
                }
                case FLOAT64 -> {
                    final double value = rs.getDouble(i);
                    if (!rs.wasNull()) {
                        builder.float64(column, value);
                    }
                }
                case DECIMAL -> {
                    final BigDecimal value = rs.getBigDecimal(i);
                    if (value != null) {
                        builder.decimal(column, value);
                    }
                }
                case BOOL -> {
                    final boolean value = rs.getBoolean(i);
                    if (!rs.wasNull()) {
                        builder.bool(column, value);
                    }
                }
                default -> {
                    final String value = rs.getString(i);
                    if (value != null) {
                        builder.string(column, value);
                    }
                }
            }
        }
        return builder.build();
    }

    static FieldType fieldType(final int sqlType) {
        return switch (sqlType) {
            case Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT -> FieldType.INT64;
            case Types.DOUBLE, Types.FLOAT, Types.REAL -> FieldType.FLOAT64;
            case Types.NUMERIC, Types.DECIMAL -> FieldType.DECIMAL;
            case Types.BOOLEAN, Types.BIT -> FieldType.BOOL;
            default -> FieldType.STRING;
        };
    }

    /** A SQL string with {@code :name} placeholders rewritten to {@code ?}, plus the ordered names. */
    private record BoundSql(String sql, List<String> params) {
    }

    static BoundSql bindNames(final String sql) {
        final List<String> names = new ArrayList<>();
        final StringBuilder rewritten = new StringBuilder();
        for (int i = 0; i < sql.length(); i++) {
            final char c = sql.charAt(i);
            // a ':' that starts an identifier and isn't part of '::' (a PostgreSQL cast)
            if (c == ':' && i + 1 < sql.length() && Character.isJavaIdentifierStart(sql.charAt(i + 1))
                    && (i == 0 || sql.charAt(i - 1) != ':')) {
                int j = i + 1;
                while (j < sql.length() && Character.isJavaIdentifierPart(sql.charAt(j))) {
                    j++;
                }
                names.add(sql.substring(i + 1, j));
                rewritten.append('?');
                i = j - 1;
            } else {
                rewritten.append(c);
            }
        }
        return new BoundSql(rewritten.toString(), names);
    }

    private static void applyParams(final PreparedStatement statement, final List<String> names,
            final FieldMap params) throws SQLException {
        for (int i = 0; i < names.size(); i++) {
            statement.setObject(i + 1, params.get(names.get(i)));
        }
    }
}
