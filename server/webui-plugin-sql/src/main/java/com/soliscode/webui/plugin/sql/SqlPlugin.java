/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.lang.System.Logger.Level;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;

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

    /** What {@link #init} read: one object, so a use before init is one check rather than five nulls. */
    private record Settings(PluginContext ctx, String jdbcUrl, String username, String password, long pollIntervalMs) {
        @Override
        public String toString() {
            return "Settings[jdbcUrl=" + jdbcUrl + ", username=" + username + ", password=<redacted>]";
        }
    }

    private volatile HealthStatus health = HealthStatus.down("not started");
    private final Set<ScheduledHandle> active = ConcurrentHashMap.newKeySet();
    private final Set<SqlQueryCursor> openCursors = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean stopped = new AtomicBoolean(true);
    private @Nullable Settings settings;   // null until init()

    /**
     * The public no-arg constructor the host instantiates this plugin with, at discovery and on each
     * (re)start. It holds no configuration until the host calls {@link #init}.
     */
    public SqlPlugin() {
        // Nothing to set up: init() reads the configuration.
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("soliscode.sql", Version.of(0, 1, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE, Capability.QUERY, Capability.COMMAND));
    }

    @Override
    public void init(final PluginContext context) {
        this.settings = new Settings(context,
                context.config().getString("jdbcUrl").orElseThrow(
                        () -> new IllegalStateException("sql plugin requires 'jdbcUrl'")),
                context.config().getString("username", ""),
                context.config().getString("password", ""),
                context.config().getLong("pollIntervalMs", 500));
        // Load the bundled JDBC driver via THIS (plugin) classloader, AFTER config validation so a bad
        // config fails before any side effect. Loading the class triggers the driver's own one-time
        // self-registration with DriverManager — idempotent (the class loads once per classloader, no matter
        // how many instances init). This is necessary because when packaged as a discoverable shaded jar
        // (#46) the plugin runs under the host's child-first isolation, where DriverManager's ServiceLoader
        // auto-discovery scans the app classpath, not the isolated plugin jar.
        ensureJdbcDriverLoaded();
    }

    private Settings settings() {
        final Settings initialised = settings;
        if (initialised == null) {
            throw new IllegalStateException("sql plugin used before init()");
        }
        return initialised;
    }

    private static void ensureJdbcDriverLoaded() {
        try {
            Class.forName("org.postgresql.Driver");
        } catch (final ClassNotFoundException e) {
            throw new IllegalStateException("the bundled PostgreSQL JDBC driver is missing from the plugin", e);
        }
    }

    @Override
    public void start() {
        stopped.set(false);
        health = HealthStatus.up();
    }

    @Override
    public void stop() {
        stopped.set(true);   // gate out any in-flight poll callbacks before tearing down
        active.forEach(ScheduledHandle::cancel);
        active.clear();
        openCursors.forEach(SqlQueryCursor::close);
        openCursors.clear();
        health = HealthStatus.down("stopped");
    }

    @Override
    public HealthStatus health() {
        return health;
    }

    private Connection connect() throws SQLException {
        final Settings config = settings();
        return DriverManager.getConnection(config.jdbcUrl(), config.username(), config.password());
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
        final AtomicBoolean subClosed = new AtomicBoolean();
        final BooleanSupplier live = () -> !subClosed.get() && !stopped.get();
        final Settings config = settings();
        final ScheduledHandle handle = config.ctx().scheduler().scheduleAtFixedRate(() -> {
            if (!live.getAsBoolean() || !polling.compareAndSet(false, true)) {
                return;   // closed/stopped, or the previous poll is still running (preserves per-key order)
            }
            try {
                pollAndDiff(query, table.keyColumns(), listener, lastRows, live);
                health = HealthStatus.up();
            } catch (final SQLException e) {
                health = HealthStatus.degraded("sql poll failed: " + e.getMessage());
                LOG.log(Level.WARNING, () -> "sql poll failed for table " + table.tableId() + ": " + e.getMessage());
            } finally {
                polling.set(false);
            }
        }, Duration.ZERO, Duration.ofMillis(config.pollIntervalMs()));
        active.add(handle);
        return () -> {
            subClosed.set(true);   // gate out a poll that is mid-flight on the scheduler thread
            handle.cancel();
            active.remove(handle);
        };
    }

    private void pollAndDiff(final String query, final List<String> keyColumns,
            final SubscriptionListener listener, final Map<RecordKey, FieldMap> lastRows,
            final BooleanSupplier live) throws SQLException {
        final Map<RecordKey, FieldMap> current = new LinkedHashMap<>();
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(query);
                ResultSet rs = statement.executeQuery()) {
            final ResultSetMetaData meta = rs.getMetaData();
            while (rs.next()) {
                current.put(recordKey(rs, keyColumns), rowToFieldMap(rs, meta));
            }
        }
        for (final Map.Entry<RecordKey, FieldMap> entry : current.entrySet()) {
            if (!live.getAsBoolean()) {
                return;   // unsubscribed/stopped mid-poll: do not emit, do not advance the baseline
            }
            if (!Objects.equals(entry.getValue(), lastRows.get(entry.getKey()))) {
                listener.onRecord(entry.getKey(), entry.getValue());   // new or changed
            }
        }
        for (final RecordKey key : lastRows.keySet()) {
            if (!live.getAsBoolean()) {
                return;
            }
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
        final String configured = settings().ctx().config().getString("query." + spec.queryRef()).orElseThrow(
                () -> new IllegalStateException("no configured query 'query." + spec.queryRef() + "'"));
        final BoundSql bound = bindNames(configured);
        Connection connection = null;
        PreparedStatement statement = null;
        ResultSet rs = null;
        SqlQueryCursor cursor = null;
        try {
            connection = connect();
            statement = connection.prepareStatement(bound.sql());
            applyParams(statement, bound.params(), spec.params());
            rs = statement.executeQuery();
            cursor = new SqlQueryCursor(connection, statement, rs, spec.pageSize(),
                    openCursors::remove);
            openCursors.add(cursor);
            return cursor;   // ownership of the JDBC resources transfers to the cursor
        } catch (final SQLException e) {
            throw new IllegalStateException("sql query '" + spec.queryRef() + "' failed", e);
        } finally {
            if (cursor == null) {   // whatever was thrown, a driver's RuntimeException included
                closeQuietly(rs);
                closeQuietly(statement);
                closeQuietly(connection);
            }
        }
    }

    @Override
    public void execute(final CommandRequest command, final CommandCallback callback) {
        final Settings config = settings();
        final String configured = config.ctx().config().getString("command." + command.commandId()).orElse(null);
        if (configured == null) {
            callback.reject("NO_SUCH_COMMAND", "no configured command", List.of());
            return;
        }
        final BoundSql bound = bindNames(configured);
        callback.ack();
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(bound.sql())) {
            applyParams(statement, bound.params(), command.params());
            // enforce the deadline: cancel the statement if it outruns the timeout, then drop the timer
            final ScheduledHandle deadline = config.ctx().scheduler().schedule(() -> cancelQuietly(statement),
                    command.timeout());
            try {
                final int affected = statement.executeUpdate();
                callback.result(FieldMap.builder().int64("rowsAffected", affected).build());
            } finally {
                deadline.cancel();
            }
        } catch (final SQLException e) {
            LOG.log(Level.WARNING, () -> "sql command '" + command.commandId() + "' failed: " + e.getMessage());
            callback.reject("SQL_ERROR", "command execution failed", List.of());   // sanitized; details in the log
        }
    }

    private static void closeQuietly(final @Nullable AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (final Exception ignored) {
                // best-effort cleanup
            }
        }
    }

    private static void cancelQuietly(final PreparedStatement statement) {
        try {
            statement.cancel();
        } catch (final SQLException ignored) {
            // best-effort: the statement may already have completed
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
                case TIMESTAMP -> {
                    final Timestamp value = rs.getTimestamp(i);
                    if (value != null) {
                        builder.int64(column, epochMicros(value.toInstant()));   // carrier: epoch micros (UTC)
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
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> FieldType.TIMESTAMP;
            default -> FieldType.STRING;
        };
    }

    private static long epochMicros(final Instant instant) {
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }

    /** A SQL string with {@code :name} placeholders rewritten to {@code ?}, plus the ordered names. */
    record BoundSql(String sql, List<String> params) {
    }

    /**
     * Rewrite {@code :name} placeholders to {@code ?}, collecting the names in order. A SQL-aware scan
     * skips quoted strings, quoted identifiers, line/block comments, dollar-quoted strings, and
     * {@code ::} casts, so a {@code :token} inside any of those is left untouched.
     */
    static BoundSql bindNames(final String sql) {
        final List<String> names = new ArrayList<>();
        final StringBuilder out = new StringBuilder(sql.length());
        final int n = sql.length();
        int i = 0;
        while (i < n) {
            final char c = sql.charAt(i);
            if (sql.startsWith("--", i)) {
                i = copyLineComment(sql, i, out);
            } else if (sql.startsWith("/*", i)) {
                i = copyBlockComment(sql, i, out);
            } else if (c == '\'' || c == '"') {
                i = copyQuoted(sql, i, c, out);
            } else if (c == '$' && dollarQuoteEnd(sql, i) > i) {
                final int end = dollarQuoteEnd(sql, i);
                out.append(sql, i, end);
                i = end;
            } else if (sql.startsWith("::", i)) {
                out.append("::");   // a cast, not a parameter
                i += 2;
            } else if (c == ':' && i + 1 < n && Character.isJavaIdentifierStart(sql.charAt(i + 1))) {
                i = bindPlaceholder(sql, i, out, names);
            } else {
                out.append(c);
                i++;
            }
        }
        return new BoundSql(out.toString(), names);
    }

    /** Bind the {@code :name} at {@code start}: record its name, write {@code ?}; returns the index past it. */
    private static int bindPlaceholder(final String sql, final int start, final StringBuilder out,
            final List<String> names) {
        int j = start + 1;
        while (j < sql.length() && Character.isJavaIdentifierPart(sql.charAt(j))) {
            j++;
        }
        names.add(sql.substring(start + 1, j));
        out.append('?');
        return j;
    }

    private static int copyLineComment(final String sql, final int start, final StringBuilder out) {
        int i = start;
        while (i < sql.length() && sql.charAt(i) != '\n') {
            out.append(sql.charAt(i++));
        }
        return i;
    }

    private static int copyBlockComment(final String sql, final int start, final StringBuilder out) {
        out.append("/*");
        int i = start + 2;
        while (i < sql.length() && !(sql.charAt(i) == '*' && i + 1 < sql.length() && sql.charAt(i + 1) == '/')) {
            out.append(sql.charAt(i++));
        }
        if (i < sql.length()) {
            out.append("*/");
            i += 2;
        }
        return i;
    }

    private static int copyQuoted(final String sql, final int start, final char quote, final StringBuilder out) {
        out.append(quote);
        int i = start + 1;
        while (i < sql.length()) {
            final char d = sql.charAt(i);
            out.append(d);
            i++;
            if (d == quote) {
                if (i < sql.length() && sql.charAt(i) == quote) {
                    out.append(quote);   // doubled quote is an escape, stay inside
                    i++;
                } else {
                    break;
                }
            }
        }
        return i;
    }

    /** End index (exclusive) of a {@code $tag$...$tag$} dollar-quoted string at {@code start}, or -1. */
    private static int dollarQuoteEnd(final String sql, final int start) {
        final int tagClose = sql.indexOf('$', start + 1);
        if (tagClose < 0) {
            return -1;
        }
        final String inner = sql.substring(start + 1, tagClose);
        if (!inner.isEmpty() && !inner.chars().allMatch(Character::isJavaIdentifierPart)) {
            return -1;   // not a dollar-quote tag (e.g. a stray '$' or a $1 positional marker)
        }
        final String tag = sql.substring(start, tagClose + 1);
        final int close = sql.indexOf(tag, tagClose + 1);
        return close < 0 ? -1 : close + tag.length();
    }

    private static void applyParams(final PreparedStatement statement, final List<String> names,
            final FieldMap params) throws SQLException {
        for (int i = 0; i < names.size(); i++) {
            statement.setObject(i + 1, params.get(names.get(i)));
        }
    }
}
