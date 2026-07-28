package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.monolith.MarketDataBackend.TableHandle;
import com.soliscode.webui.protocol.v1.ColumnSchema;
import com.soliscode.webui.protocol.v1.ColumnType;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.vtable.VirtualTable;

/**
 * Runs the active metadata's virtual tables in the UI server (issue #45). Each virtual table's pipeline
 * consumes its inputs by {@link MaterializedTable#tap tapping} their materialized tables — a source table's,
 * or an upstream virtual table's OUTPUT table (so a virtual-table DAG fans out locally) — which delivers a
 * consistent snapshot then the live, self-healing delta stream. The pipeline's output is sinked into a local
 * {@link MaterializedTable} registered as a {@link TableHandle}, so {@code SwpEndpoint} serves the virtual
 * table exactly like a source table. Nothing is republished onto the shared bus (one evaluation per UI
 * server), and the ref-counting {@link com.soliscode.webui.view.vtable.VirtualTableRegistry} is NOT used —
 * a virtual table's lifecycle here is the METADATA lifecycle (defined ⇒ running), not the subscription
 * lifecycle.
 *
 * <p>Reconciliation on each activation: a virtual table is (re)built when its compiled spec changes; because
 * a downstream depends on an upstream's output schema/data, ANY change rebuilds the whole set — torn down in
 * reverse dependency order (a dependent detaches its tap from an upstream before the upstream is closed) and
 * rebuilt in dependency order (an upstream's output exists and is seeded before a downstream taps it). A
 * persisting id REUSES its output {@link MaterializedTable} (cleared + reseeded), so live subscribers over it
 * are re-snapshotted rather than stranded. A virtual table whose input has no materialized table (a metadata
 * source the monolith doesn't run) is skipped — its transitive demand is a tracked follow-up.
 */
final class VirtualTableService implements MetadataChangeListener {

    private static final Logger log = LoggerFactory.getLogger(VirtualTableService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, TableHandle> tables;
    /** Running virtual tables in dependency order (upstream before downstream); teardown reverses it. */
    private final Map<String, Running> running = new LinkedHashMap<>();

    private record Running(VirtualTableCatalog.Compiled compiled, MaterializedTable output, VirtualTable table) {
    }

    VirtualTableService(final Map<String, TableHandle> servedTables) {
        this.tables = servedTables;
    }

    @Override
    public synchronized void onActivated(final AppDefinition definition) {
        final VirtualTableCatalog catalog;
        try {
            catalog = VirtualTableSpecParser.parse(MAPPER.readTree(definition.json()));
        } catch (final JsonProcessingException | RuntimeException e) {
            // The definition already passed the publish gate; leave running virtual tables as-is rather than
            // tearing them down over an unexpected parse failure.
            log.warn("could not compile virtual tables for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
            return;
        }
        reconcile(catalog);
    }

    private void reconcile(final VirtualTableCatalog catalog) {
        // The virtual tables that can run, in dependency order: every input is either a registered source
        // table (has a materialized table to tap) or an already-desired upstream virtual table.
        final Map<String, VirtualTableCatalog.Compiled> desired = new LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> {
            if (compiled.immediateInputs().stream().allMatch(input -> tappable(input, catalog, desired))) {
                desired.put(id, compiled);
            } else {
                log.info("virtual table {} has an input with no materialized table — skipped", id);
            }
        });

        if (unchanged(desired)) {
            return;
        }

        // Teardown in REVERSE dependency order; keep a persisting id's output table for reuse.
        final List<String> teardownOrder = new ArrayList<>(running.keySet());
        Collections.reverse(teardownOrder);
        final Map<String, MaterializedTable> reusable = new LinkedHashMap<>();
        for (final String id : teardownOrder) {
            final Running current = running.get(id);
            current.table().close(); // closes its input taps
            if (desired.containsKey(id)) {
                reusable.put(id, current.output());
            } else {
                tables.remove(id);
            }
        }
        running.clear();

        // Rebuild in dependency order (an upstream output exists + is seeded before a downstream taps it).
        desired.forEach((id, compiled) -> instantiate(id, compiled, catalog, desired, reusable.get(id)));
    }

    private void instantiate(final String id, final VirtualTableCatalog.Compiled compiled,
            final VirtualTableCatalog catalog, final Map<String, VirtualTableCatalog.Compiled> desired,
            final MaterializedTable reusedOutput) {
        final MaterializedTable output = reusedOutput != null ? reusedOutput : new MaterializedTable(id);
        output.apply(new RecordDelta.Clear()); // reset stale rows; the pipeline reseeds from the input taps
        final Map<String, Map<String, FieldType>> inputSchemas = new LinkedHashMap<>();
        for (final String input : compiled.immediateInputs()) {
            inputSchemas.put(input, schemaOf(input, catalog, desired));
        }
        // Consume each input via a tap of its materialized table: the tap delivers a consistent snapshot then
        // the live, self-healing stream. The VirtualTable closes these taps on close().
        final VirtualTable.SourceSubscriber subscriber = (tableId, onDelta) ->
                tables.get(tableId).table().tap(onDelta::accept);
        final VirtualTable table = VirtualTable.instantiate(compiled.spec(), inputSchemas, subscriber, output::apply);
        tables.put(id, new TableHandle(output, columns(compiled.outputSchema())));
        running.put(id, new Running(compiled, output, table));
        log.info("virtual table instantiated + served: {} over {}", id, compiled.immediateInputs());
    }

    /** Tear down every running virtual table (reverse dependency order) — detaches its input taps. */
    synchronized void shutdown() {
        final List<String> order = new ArrayList<>(running.keySet());
        Collections.reverse(order);
        for (final String id : order) {
            running.get(id).table().close();
            tables.remove(id);
        }
        running.clear();
    }

    /** An input is tappable when it's a registered source table or an already-desired upstream virtual table. */
    private boolean tappable(final String input, final VirtualTableCatalog catalog,
            final Map<String, VirtualTableCatalog.Compiled> desired) {
        return catalog.sourceSchemas().containsKey(input) ? tables.containsKey(input) : desired.containsKey(input);
    }

    private boolean unchanged(final Map<String, VirtualTableCatalog.Compiled> desired) {
        return running.size() == desired.size() && desired.entrySet().stream().allMatch(entry -> {
            final Running current = running.get(entry.getKey());
            return current != null && current.compiled().equals(entry.getValue());
        });
    }

    private static Map<String, FieldType> schemaOf(final String input, final VirtualTableCatalog catalog,
            final Map<String, VirtualTableCatalog.Compiled> desired) {
        final Map<String, FieldType> source = catalog.sourceSchemas().get(input);
        return source != null ? source : desired.get(input).outputSchema();
    }

    private static List<ColumnSchema> columns(final Map<String, FieldType> schema) {
        final List<ColumnSchema> cols = new ArrayList<>();
        schema.forEach((id, type) ->
                cols.add(ColumnSchema.newBuilder().setId(id).setType(columnType(type)).build()));
        return cols;
    }

    private static ColumnType columnType(final FieldType type) {
        return switch (type) {
            case STRING -> ColumnType.COLUMN_TYPE_STRING;
            case INT64 -> ColumnType.COLUMN_TYPE_INT64;
            case FLOAT64 -> ColumnType.COLUMN_TYPE_FLOAT64;
            case DECIMAL -> ColumnType.COLUMN_TYPE_DECIMAL;
            case BOOL -> ColumnType.COLUMN_TYPE_BOOL;
            case TIMESTAMP -> ColumnType.COLUMN_TYPE_TIMESTAMP;
            case ENUM -> ColumnType.COLUMN_TYPE_ENUM;
            case BYTES -> ColumnType.COLUMN_TYPE_BYTES;
        };
    }
}
