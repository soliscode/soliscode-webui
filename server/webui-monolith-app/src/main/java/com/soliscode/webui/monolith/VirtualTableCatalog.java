/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.view.vtable.VirtualTableSpec;

/**
 * The virtual tables of one Application Definition, compiled from its doc-07 JSON (issue #45). Produced by
 * {@link VirtualTableSpecParser}: it bridges the JSON pipeline shape to the typed {@link VirtualTableSpec}
 * the view engine runs, resolves each virtual table's declared output schema (needed to serve SUBSCRIBED
 * and to type a downstream virtual table that reads it), and records the dependency edges the runtime uses
 * to subscribe inputs and to count demand transitively down to physical sources.
 *
 * @param sourceSchemas physical (source) table id → its {@code column → type} schema (in declaration order)
 * @param sourceFeeds   physical table id → what it declares about HOW its rows arrive (ADR-0035 §4)
 * @param virtualTables virtual table id → its compiled form, in dependency order (inputs before dependents)
 * @param refusals      virtual table id → why it did NOT compile (#188). Per table rather than one
 *                      throw, so the publish gate can tell an author about every broken table in a
 *                      document instead of the first one the resolution loop happened to reach. A
 *                      refused table is absent from {@link #virtualTables}, so the serve side skips
 *                      it through the checks it already has, and a table that DEPENDS on a refused
 *                      one is refused too — it can never become resolvable.
 */
public record VirtualTableCatalog(
        Map<String, Map<String, FieldType>> sourceSchemas,
        Map<String, DeclaredFeed> sourceFeeds,
        Map<String, VirtualTableCatalog.Compiled> virtualTables,
        Map<String, String> refusals) {

    /**
     * A catalog with nothing refused — the shape every caller had before #188.
     *
     * @param schemas  physical table id → its {@code column → type} schema
     * @param feeds    physical table id → how its rows arrive
     * @param compiled virtual table id → its compiled form, in dependency order
     */
    public VirtualTableCatalog(final Map<String, Map<String, FieldType>> schemas,
            final Map<String, DeclaredFeed> feeds,
            final Map<String, VirtualTableCatalog.Compiled> compiled) {
        this(schemas, feeds, compiled, Map.of());
    }

    /** Copies every map immutably, keeping the declaration and dependency order of all but {@code sourceFeeds}. */
    public VirtualTableCatalog {
        // Ordered for the same reason as the others: an author reading a publish refusal should see
        // the tables in document order, not hash order.
        refusals = Collections.unmodifiableMap(new LinkedHashMap<>(refusals));
        // Collected in the SAME walk as the schemas and params (slice 5c-ii). The data-state path
        // needs to know which physical tables materialise — a push table has nothing to say about
        // truncation, so it is ignorable in a read set rather than unknown — and the alternative was
        // a second walk of the document inside the same listener, which is the two-parse drift
        // 5b-i existed to remove.
        sourceFeeds = Map.copyOf(sourceFeeds);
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
     * @param params                this table's own declared params (ADR-0035 §5) — empty for an unscoped
     *                              virtual table
     * @param scopes                the map that carries this table's params into its inputs; the
     *                              translation demand uses
     * @param scopedInputs          every table in this pipeline's closure that declares params — whether or
     *                              not THIS table does. A pipeline can touch a scope without declaring one
     *                              (a literal-pinned input, or an input param nothing maps), and such a
     *                              table is no more servable than a scoped one until a scope can travel:
     *                              see {@code VirtualTableService}
     */
    public record Compiled(
            VirtualTableSpec spec,
            Map<String, FieldType> outputSchema,
            List<String> key,
            Set<String> immediateInputs,
            Set<String> physicalSourceClosure,
            List<ScopeParam> params,
            VirtualScopes.ScopedVirtualTable scopes,
            Set<String> scopedInputs) {

        /** Copies every collection immutably, keeping the order of {@code outputSchema}. */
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
