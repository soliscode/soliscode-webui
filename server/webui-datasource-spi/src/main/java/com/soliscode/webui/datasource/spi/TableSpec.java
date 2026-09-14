package com.soliscode.webui.datasource.spi;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;

/**
 * Identifies a table a plugin is asked to serve, derived from the metadata table definition
 * (plugin-spi.md): the table id, key columns, the typed {@link TableSchema}, and free-form source
 * options. The schema is authoritative for the table's column types (snapshot/query results reference it
 * rather than re-declaring a schema); every key column must appear in it.
 */
public record TableSpec(String tableId, List<String> keyColumns, TableSchema schema,
        Map<String, String> sourceOptions, List<Param> params) {

    /**
     * Where a param's value is allowed to come from (ADR-0035 §6).
     *
     * <p>This travels with the table rather than living only in metadata because the rule it feeds is
     * a JOIN of two facts neither side holds alone: metadata says where a value comes from, and the
     * plugin's {@link PluginDescriptor#entitlementParams()} says which params decide what a caller is
     * allowed to see. Only the host sees both, so only the host can refuse the combination.
     */
    public enum Provenance {
        /** Supplied by the client. UNTRUSTED — a source resolving it must confine it (§6). */
        CLIENT,
        /** Fixed by the document; the client cannot influence it. */
        LITERAL,
        /** Taken from the session. The only provenance an entitlement-bearing param may have. */
        PRINCIPAL
    }

    /**
     * One declared param: the name a source is handed, the COLUMN a row carries it in, and where its
     * value may come from.
     *
     * <p><strong>The id and the column are two different names and must both be kept.</strong> A param
     * is addressed by `id` everywhere a value travels — demand scopes, `SubscriptionRequest`, a
     * plugin's `supportedParams` — and by `column` everywhere a ROW is examined, because that is the
     * field a row actually carries. Metadata lets them differ (`{"id": "directory", "column": "dir"}`)
     * and an earlier version of this record kept only the id, so the attribution guard looked for a
     * column named `directory`, found none, and dropped every row of a table that had published
     * cleanly. A naming convenience became total data loss, which is why the column is a component
     * rather than something a caller is trusted to remember.
     *
     * @param id         the param name, as the plugin and the demand scope know it
     * @param column     the column a row carries this param's value in; defaults to {@code id}
     * @param provenance where its value is permitted to originate
     */
    public record Param(String id, String column, Provenance provenance) {
        public Param {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(provenance, "provenance");
            if (id.isBlank()) {
                throw new IllegalArgumentException("a param id must not be blank");
            }
            if (column.isBlank()) {
                throw new IllegalArgumentException("a param column must not be blank: " + id);
            }
        }

        /** A param whose column is its id — the ordinary case. */
        public Param(final String paramId, final Provenance origin) {
            this(paramId, paramId, origin);
        }

        /** A client-supplied param whose column is its id — the ordinary case, and the untrusted one. */
        public static Param of(final String id) {
            return new Param(id, id, Provenance.CLIENT);
        }
    }

    /**
     * The pre-ADR-0035 shape, kept so every existing construction compiles and means the same: a
     * table that declares no params is unscoped, which is what every table was.
     *
     * @param id       the table id
     * @param keys     its key columns
     * @param columns  its schema
     * @param options  source-specific static options
     */
    public TableSpec(final String id, final List<String> keys, final TableSchema columns,
            final Map<String, String> options) {
        this(id, keys, columns, options, List.<Param>of());
    }

    public TableSpec {
        Objects.requireNonNull(tableId, "tableId");
        Objects.requireNonNull(keyColumns, "keyColumns");
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(sourceOptions, "sourceOptions");
        if (tableId.isBlank()) {
            throw new IllegalArgumentException("tableId must not be blank");
        }
        if (keyColumns.isEmpty()) {
            throw new IllegalArgumentException("a table must have at least one key column");
        }
        Objects.requireNonNull(params, "params");
        keyColumns = List.copyOf(keyColumns);
        sourceOptions = Map.copyOf(sourceOptions);
        params = List.copyOf(params);
        if (params.stream().map(Param::id).distinct().count() != params.size()) {
            throw new IllegalArgumentException("duplicate param id in table '" + tableId + "': "
                    + params.stream().map(Param::id).toList());
        }
        for (final String keyColumn : keyColumns) {
            if (!schema.contains(keyColumn)) {
                throw new IllegalArgumentException("key column '" + keyColumn + "' is not in the table schema");
            }
        }
    }

    /** A table with an explicit schema and no source options. */
    public static TableSpec of(final String tableId, final List<String> keyColumns, final TableSchema schema) {
        return new TableSpec(tableId, keyColumns, schema, Map.of());
    }

    /**
     * A table whose only known columns are its (string) keys — the minimal schema for a SUBSCRIBE-only
     * source that streams full rows without a declared column schema.
     */
    public static TableSpec of(final String tableId, final List<String> keyColumns) {
        return new TableSpec(tableId, keyColumns, keyOnlySchema(keyColumns), Map.of());
    }

    private static TableSchema keyOnlySchema(final List<String> keyColumns) {
        return new TableSchema(keyColumns.stream()
                .map(keyColumn -> TableSchema.column(keyColumn, FieldType.STRING)).toList());
    }
}
