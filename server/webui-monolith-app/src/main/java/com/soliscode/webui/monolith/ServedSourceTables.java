/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.ColumnType;

/**
 * The monolith's bus-fed served set, derived from the active Application Definition at startup
 * (demo-system-app.md §serving path): every {@code type: "source"} table whose dataSource's
 * {@code adapterGroup} is this host's gets a feed, a demand entry, and a {@code TableHandle} whose
 * {@link ColumnSchema}s come from the metadata columns. The derivation applies the same predicate as
 * {@code MetadataSourceReconciler} (a keyless in-group table is skipped, not fatal) so the serving
 * and adapter sides never disagree; a <b>broken</b> definition — an unmappable column type, or a
 * source table bound to a dataSource that doesn't exist — throws, aborting boot (fail-fast), while a
 * legitimately empty in-group set derives to empty (the app serves no streaming tables).
 *
 * <p>The static {@code tree} fixture is gated on the definition actually declaring a {@code tree}
 * source table bound to an out-of-group source (demo.json/dev-harness bind it to the group-less
 * {@code src.simulator} placeholder): {@link #treeSchema()} is its declared schema, or null when the
 * active app (e.g. {@code demo-system}) doesn't declare it — the fixture follows the metadata.
 *
 * <p>The set is <b>frozen at boot</b> (a republish that adds a source table still yields
 * UNKNOWN_TABLE until restart) — the recorded ADR-0021/O4 residual; live adoption of the served set
 * is the follow-up, with the issue-#45 STALE path for schema changes.
 */
final class ServedSourceTables {

    /** The static demo tree fixture's table id (seeded by the app, not a plugin). */
    static final String TREE_TABLE_ID = MarketDataBackend.TREE_TABLE_REF;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, List<ColumnSchema>> tables;
    private final Map<String, List<ScopeParam>> params;
    private final @Nullable List<ColumnSchema> treeSchema;

    private ServedSourceTables(final Map<String, List<ColumnSchema>> served,
            final Map<String, List<ScopeParam>> declaredParams,
            final @Nullable List<ColumnSchema> treeColumns) {
        this.params = Map.copyOf(declaredParams);
        // unmodifiableMap (not Map.copyOf) — declaration order is part of the contract.
        this.tables = Collections.unmodifiableMap(served);
        this.treeSchema = treeColumns;
    }

    /** Derive the served set for {@code adapterGroup} from {@code definition}; throws on a broken one. */
    static ServedSourceTables derive(final AppDefinition definition, final String adapterGroup) {
        final JsonNode root = read(definition);
        final Map<String, String> groupBySource = groupBySource(root);
        final Map<String, List<ColumnSchema>> served = new LinkedHashMap<>();
        final Map<String, List<ScopeParam>> declaredParams = new LinkedHashMap<>();
        List<ColumnSchema> treeColumns = null;
        for (final JsonNode table : root.path("tables")) {
            if (!"source".equals(table.path("type").asText())) {
                continue;
            }
            final String id = table.path("id").asText("");
            final String source = table.path("source").asText("");
            if (id.isEmpty() || source.isEmpty()) {
                continue;   // publish validation forbids this; never fatal here
            }
            final String group = groupBySource.get(source);
            if (group == null) {
                throw new IllegalStateException("metadata for " + definition.appId() + " " + definition.version()
                        + ": source table '" + id + "' is bound to undeclared dataSource '" + source + "'");
            }
            if (!adapterGroup.equals(group)) {
                if (TREE_TABLE_ID.equals(id)) {
                    treeColumns = columns(definition, table);   // the app-seeded fixture, gated on declaration
                }
                continue;   // another group's table (or the group-less placeholder) — not served here
            }
            if (table.path("key").isEmpty()) {
                continue;   // reconciler parity: a keyless in-group table is skipped on both sides
            }
            // The table's declared SCOPE params (ADR-0035). Carried here because the UI-server tier is
            // where an incoming value is validated, and validating it needs the declaration.
            //
            // Parsed BEFORE the table is served, not after. The order is the guarantee: a table whose
            // params cannot be read must not end up in `served` WITHOUT them, because a served table
            // with no declared params takes `ScopeResolver`'s declares-no-params path — an empty wire
            // scope is then accepted and `ScopePredicate` builds no membership predicate at all. That
            // is a leak rather than a narrowing, and it is reachable for any table whose only param is
            // `principal`, since a client sends nothing for one by design. Publish refuses such a
            // document today, so this is a belt behind a working gate; it is ordered this way so the
            // invariant holds structurally rather than by argument about who validated first.
            final List<ScopeParam> params = declaredParams(table);
            served.put(id, columns(definition, table));
            if (!params.isEmpty()) {
                declaredParams.put(id, params);
            }
        }
        return new ServedSourceTables(served, declaredParams, treeColumns);
    }

    /** Each declared dataSource's id → its adapter group. */
    private static Map<String, String> groupBySource(final JsonNode root) {
        final Map<String, String> groupBySource = new LinkedHashMap<>();
        for (final JsonNode dataSource : root.path("dataSources")) {
            groupBySource.put(dataSource.path("id").asText(""), dataSource.path("adapterGroup").asText(""));
        }
        return groupBySource;
    }

    /** A table's declared scope params, none when it has no {@code params} array. */
    private static List<ScopeParam> declaredParams(final JsonNode table) {
        return table.path("params").isArray()
                ? table.path("params").valueStream().map(ScopeParam::of).toList()
                : List.of();
    }

    /** The bus-fed tables to serve, in declaration order: table id → announced column schema. */
    Map<String, List<ColumnSchema>> tables() {
        return tables;
    }

    /** A served table's declared scope params (ADR-0035), empty for an unparameterised one. */
    List<ScopeParam> paramsOf(final String tableId) {
        return params.getOrDefault(tableId, List.of());
    }

    /** The declared {@code tree} fixture schema, or null when the active app doesn't declare it. */
    @Nullable List<ColumnSchema> treeSchema() {
        return treeSchema;
    }

    private static JsonNode read(final AppDefinition definition) {
        try {
            return MAPPER.readTree(definition.json());
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException("metadata for " + definition.appId() + " " + definition.version()
                    + " is not parseable JSON", e);
        }
    }

    private static List<ColumnSchema> columns(final AppDefinition definition, final JsonNode table) {
        final List<ColumnSchema> columns = new ArrayList<>();
        for (final JsonNode column : table.path("columns")) {
            final String id = column.path("id").asText("");
            final String type = column.path("type").asText("");
            columns.add(ColumnSchema.newBuilder()
                    .setId(id)
                    .setType(columnType(definition, table.path("id").asText(""), id, type))
                    .build());
        }
        return List.copyOf(columns);
    }

    /** Doc-07 column type → protocol {@link ColumnType}; unknown is a broken definition (fail-fast). */
    private static ColumnType columnType(final AppDefinition definition, final String table,
            final String column, final String type) {
        return switch (type) {
            case "string" -> ColumnType.COLUMN_TYPE_STRING;
            case "int64" -> ColumnType.COLUMN_TYPE_INT64;
            case "float64" -> ColumnType.COLUMN_TYPE_FLOAT64;
            case "decimal" -> ColumnType.COLUMN_TYPE_DECIMAL;
            case "bool" -> ColumnType.COLUMN_TYPE_BOOL;
            case "timestamp" -> ColumnType.COLUMN_TYPE_TIMESTAMP;
            case "enum" -> ColumnType.COLUMN_TYPE_ENUM;
            case "bytes" -> ColumnType.COLUMN_TYPE_BYTES;
            default -> throw new IllegalStateException("metadata for " + definition.appId() + " "
                    + definition.version() + ": table '" + table + "' column '" + column
                    + "' has unmappable type '" + type + "'");
        };
    }
}
