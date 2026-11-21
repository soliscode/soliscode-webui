/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;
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
 *
 * @param tableId       the table id, as named in the metadata; never blank
 * @param keyColumns    the columns whose values together identify a row; at least one, each in
 *                      {@code schema}
 * @param schema        the table's typed columns
 * @param sourceOptions source-specific static options from the table definition
 * @param params        the params the table declares (ADR-0035); empty for an unscoped table, ids unique
 * @param feed          how the table's rows arrive, and how often a pull table is re-read
 */
public record TableSpec(String tableId, List<String> keyColumns, TableSchema schema,
        Map<String, String> sourceOptions, List<Param> params, Feed feed) {

    /** How a table's rows reach the framework (ADR-0035 §4). */
    public enum Mode {
        /** The plugin pushes keyed records to a listener — every table before ADR-0035. */
        SUBSCRIBE,
        /** The plugin answers {@code snapshot}; the framework re-materialises and diffs. */
        SNAPSHOT
    }

    /**
     * A table's feed: how its rows arrive, and how often the framework asks for them again.
     *
     * <p><strong>Per TABLE, not per plugin.</strong> One plugin can serve both — demo-system pushes
     * its process and history tables and polls its thread table — so a plugin-level flag could not
     * express the case that motivated this. The plugin declares what it is WILLING to do
     * ({@link Capability#SNAPSHOT}); the table declares what it IS.
     *
     * @param mode    how rows arrive; {@link Mode#SUBSCRIBE} for every table that predates this
     * @param refresh how often to re-materialise a SNAPSHOT table, or {@link Duration#ZERO} for
     *                never — a cadence nobody chose is a poll nobody budgeted (§4)
     */
    public record Feed(Mode mode, Duration refresh) {
        /**
         * Validates the feed.
         *
         * @throws NullPointerException     if {@code mode} or {@code refresh} is null
         * @throws IllegalArgumentException if {@code refresh} is negative, or non-zero on a
         *                                  {@link Mode#SUBSCRIBE} feed
         */
        public Feed {
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(refresh, "refresh");
            if (refresh.isNegative()) {
                throw new IllegalArgumentException("refresh must not be negative: " + refresh);
            }
            if (mode == Mode.SUBSCRIBE && !refresh.isZero()) {
                // A cadence on a pushing table is a declaration nothing would honour, and a value
                // nothing reads is indistinguishable from one that works.
                throw new IllegalArgumentException("a subscribe-mode table has no refresh cadence");
            }
        }

        /**
         * The default: the plugin pushes, and nothing re-materialises.
         *
         * @return a {@link Mode#SUBSCRIBE} feed with no refresh cadence
         */
        public static Feed pushed() {
            return new Feed(Mode.SUBSCRIBE, Duration.ZERO);
        }

        /**
         * A pull table refreshed on a cadence; {@link Duration#ZERO} means only on a param change.
         *
         * @param every how often the framework re-reads the table; not negative
         * @return a {@link Mode#SNAPSHOT} feed
         * @throws IllegalArgumentException if {@code every} is negative
         */
        public static Feed polled(final Duration every) {
            return new Feed(Mode.SNAPSHOT, every);
        }

        /**
         * Whether the framework pulls this table through {@code snapshot}.
         *
         * @return {@code true} for a {@link Mode#SNAPSHOT} feed
         */
        public boolean isPull() {
            return mode == Mode.SNAPSHOT;
        }
    }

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
        /**
         * Validates the param.
         *
         * @throws NullPointerException     if any component is null
         * @throws IllegalArgumentException if {@code id} or {@code column} is blank
         */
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

        /**
         * A param whose column is its id — the ordinary case.
         *
         * @param paramId the param name, also used as its column
         * @param origin  where its value is permitted to originate
         */
        public Param(final String paramId, final Provenance origin) {
            this(paramId, paramId, origin);
        }

        /**
         * A client-supplied param whose column is its id — the ordinary case, and the untrusted one.
         *
         * @param id the param name, also used as its column
         * @return a {@link Provenance#CLIENT} param
         */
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

    /**
     * The pre-slice-4 shape: a table whose plugin pushes it.
     *
     * @param id       the table id
     * @param keys     its key columns
     * @param columns  its schema
     * @param options  source-specific static options
     * @param declared the params it declares
     */
    public TableSpec(final String id, final List<String> keys, final TableSchema columns,
            final Map<String, String> options, final List<Param> declared) {
        this(id, keys, columns, options, declared, Feed.pushed());
    }

    /**
     * Validates the spec and takes unmodifiable copies of its collections.
     *
     * @throws NullPointerException     if any component is null
     * @throws IllegalArgumentException if {@code tableId} is blank, {@code keyColumns} is empty or names a
     *                                  column not in {@code schema}, or two params share an id
     */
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
        Objects.requireNonNull(feed, "feed");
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

    /**
     * A table with an explicit schema and no source options; it declares no params and is pushed.
     *
     * @param tableId    the table id
     * @param keyColumns its key columns
     * @param schema     its schema, which must contain every key column
     * @return the spec
     */
    public static TableSpec of(final String tableId, final List<String> keyColumns, final TableSchema schema) {
        return new TableSpec(tableId, keyColumns, schema, Map.of());
    }

    /**
     * A table whose only known columns are its (string) keys — the minimal schema for a SUBSCRIBE-only
     * source that streams full rows without a declared column schema.
     *
     * @param tableId    the table id
     * @param keyColumns its key columns, each typed {@link FieldType#STRING}
     * @return the spec, with no source options and no params, pushed
     */
    public static TableSpec of(final String tableId, final List<String> keyColumns) {
        return new TableSpec(tableId, keyColumns, keyOnlySchema(keyColumns), Map.of());
    }

    private static TableSchema keyOnlySchema(final List<String> keyColumns) {
        return new TableSchema(keyColumns.stream()
                .map(keyColumn -> TableSchema.column(keyColumn, FieldType.STRING)).toList());
    }
}
