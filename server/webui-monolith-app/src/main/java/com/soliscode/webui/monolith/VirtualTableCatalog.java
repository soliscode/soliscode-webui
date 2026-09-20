package com.soliscode.webui.monolith;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.view.vtable.VirtualTableSpec;

/**
 * The virtual tables of one Application Definition, compiled from its doc-07 JSON (issue #45). Produced by
 * {@link VirtualTableSpecParser}: it bridges the JSON pipeline shape to the typed {@link VirtualTableSpec}
 * the view engine runs, resolves each virtual table's declared output schema (needed to serve SUBSCRIBED
 * and to type a downstream virtual table that reads it), and records the dependency edges the runtime uses
 * to subscribe inputs and to count demand transitively down to physical sources.
 *
 * @param sourceSchemas physical (source) table id → its {@code column → type} schema (in declaration order)
 * @param virtualTables virtual table id → its compiled form, in dependency order (inputs before dependents)
 */
public record VirtualTableCatalog(
        Map<String, Map<String, FieldType>> sourceSchemas,
        Map<String, VirtualTableCatalog.Compiled> virtualTables) {

    public VirtualTableCatalog {
        // LinkedHashMap copies (not Map.copyOf): source column order and the virtual-table dependency
        // order both matter — SUBSCRIBED schemas are ordered, and the runtime instantiates in this order.
        sourceSchemas = orderedCopy(sourceSchemas);
        virtualTables = Collections.unmodifiableMap(new LinkedHashMap<>(virtualTables));
    }

    private static Map<String, Map<String, FieldType>> orderedCopy(
            final Map<String, Map<String, FieldType>> schemas) {
        final Map<String, Map<String, FieldType>> copy = new LinkedHashMap<>();
        schemas.forEach((table, schema) ->
                copy.put(table, Collections.unmodifiableMap(new LinkedHashMap<>(schema))));
        return Collections.unmodifiableMap(copy);
    }

    /**
     * One compiled virtual table.
     *
     * @param spec                  the typed pipeline the view engine's factory runs
     * @param outputSchema          the virtual table's output {@code column → type} schema (ordered)
     * @param key                   the declared key columns (doc-07 top-level {@code key})
     * @param immediateInputs       the tables the pipeline reads directly (source or virtual)
     * @param physicalSourceClosure every physical source table this virtual table depends on, transitively
     *                              (through virtual-table inputs) — the set the runtime places demand on
     */
    public record Compiled(
            VirtualTableSpec spec,
            Map<String, FieldType> outputSchema,
            List<String> key,
            Set<String> immediateInputs,
            Set<String> physicalSourceClosure,
            /** This table's own declared params (ADR-0035 §5) — empty for an unscoped virtual table. */
            List<ScopeParam> params,
            /** Its params and the map that carries them into its inputs; the translation demand uses. */
            VirtualScopes.ScopedVirtualTable scopes,
            /**
             * Every table in this pipeline's closure that declares params — whether or not THIS
             * table does. A pipeline can touch a scope without declaring one (a literal-pinned
             * input, or an input param nothing maps), and such a table is no more servable than a
             * scoped one until a scope can travel: see {@code VirtualTableService}.
             */
            Set<String> scopedInputs) {

        public Compiled {
            params = List.copyOf(params);
            scopedInputs = Set.copyOf(scopedInputs);
            // The output schema is ordered (SUBSCRIBED is ordered) — a LinkedHashMap copy, not Map.copyOf.
            outputSchema = Collections.unmodifiableMap(new LinkedHashMap<>(outputSchema));
            key = List.copyOf(key);
            immediateInputs = Set.copyOf(immediateInputs);
            physicalSourceClosure = Set.copyOf(physicalSourceClosure);
        }
    }
}
