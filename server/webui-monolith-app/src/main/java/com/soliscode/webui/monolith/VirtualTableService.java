package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldType;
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
 * persisting id REUSES its output {@link MaterializedTable}, reseeded ATOMICALLY (a minimal diff under one
 * commit, no Clear churn), so live subscribers over it remain attached and converge via the diff rather than
 * being stranded. A virtual table whose input has no materialized table (a metadata
 * source the monolith doesn't run) is skipped — its transitive demand is a tracked follow-up.
 */
final class VirtualTableService implements MetadataChangeListener {

    private static final Logger log = LoggerFactory.getLogger(VirtualTableService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, TableHandle> tables;
    private final DemandCoordinator coordinator;
    private final Set<String> baseDemand;
    /** The served tables that declare params (ADR-0035) — never demanded unscoped. */
    private final Set<String> parameterised;
    private final SchemaChangeInvalidator invalidator;
    /** Running virtual tables in dependency order (upstream before downstream); teardown reverses it. */
    private final Map<String, Running> running = new LinkedHashMap<>();

    private record Running(VirtualTableCatalog.Compiled compiled, MaterializedTable output, VirtualTable table) {
    }

    /**
     * Notified when a virtual table's OUTPUT SCHEMA changes on a rebuild (so the served fresh table has a
     * different schema than the one live subscribers captured), so the SWP layer can fence + STALE-reject the
     * now-stale subscriptions and prompt a re-subscribe (#45).
     */
    @FunctionalInterface
    interface SchemaChangeInvalidator {
        void schemaChanged(String tableRef, Map<String, FieldType> newSchema);
    }

    VirtualTableService(final Map<String, TableHandle> servedTables) {
        this(servedTables, (ref, schema) -> {
            // no SWP layer wired (tests): a schema change just serves the fresh table
        });
    }

    VirtualTableService(final Map<String, TableHandle> servedTables,
            final SchemaChangeInvalidator schemaChangeInvalidator) {
        this(servedTables, schemaChangeInvalidator, null, Set.of(), Set.of());
    }

    /**
     * @param demandCoordinator the one writer of demand, or null to serve without contributing any
     * @param servedSources     the directly-served source tables (the demand base)
     * @param withParams        those of them that declare params — never demanded unscoped
     */
    VirtualTableService(final Map<String, TableHandle> servedTables,
            final SchemaChangeInvalidator schemaChangeInvalidator,
            final DemandCoordinator demandCoordinator, final Set<String> servedSources,
            final Set<String> withParams) {
        this.tables = servedTables;
        this.invalidator = schemaChangeInvalidator;
        this.coordinator = demandCoordinator;
        this.baseDemand = Set.copyOf(servedSources);
        this.parameterised = Set.copyOf(withParams);
    }

    @Override
    public synchronized void onActivated(final AppDefinition definition) {
        final VirtualTableCatalog catalog;
        try {
            catalog = VirtualTableSpecParser.parse(MAPPER.readTree(definition.json()));
        } catch (final JsonProcessingException | RuntimeException e) {
            contributeDemand(definition, null);
            // The definition already passed the publish gate; leave running virtual tables as-is rather than
            // tearing them down over an unexpected parse failure. ERROR, not warn: the parser refuses the
            // whole CATALOG on one bad table, so an unrelated virtual table stops being served too, and the
            // likeliest trigger publishes completely clean — a source that gained `params` while a pipeline
            // reading it has no `paramMap`. Per-table isolation is tracked separately (#188).
            log.error("could not compile virtual tables for {} {} — NO virtual table is served: {}",
                    definition.appId(), definition.version(), e.getMessage());
            return;
        }
        // ONE activation snapshot (ADR-0035 §5, slice 5b): serving and demand come from the SAME
        // parse. They used to be two listeners parsing the same document independently — the drift
        // shape this issue has paid for repeatedly, and the reason a handle could exist while the
        // demand contribution described a different set of tables. Serve first, then contribute:
        // demand is a statement about what the served set needs, so it cannot be computed before
        // the served set is known.
        reconcile(catalog);
        contributeDemand(definition, catalog);
    }

    /**
     * Contribute this activation's metadata demand: the directly-served sources UNION every virtual
     * table's transitive physical-source closure (#45).
     *
     * <p>A CONTRIBUTION, not a publish (ADR-0035): `DemandPublisher.demand` is a full-set replace
     * per UI server, so metadata and the live subscriptions writing independently would clobber each
     * other last-writer-wins; the coordinator unions them and publishes once.
     *
     * <p>A null {@code catalog} means the parse failed — declare the base demand (the directly
     * served sources) rather than dropping demand entirely, exactly as the separate listener did.
     */
    private void contributeDemand(final AppDefinition definition, final VirtualTableCatalog catalog) {
        if (coordinator == null) {
            return;   // no demand wiring (tests construct the service with the serving half alone)
        }
        final Set<String> demand = new LinkedHashSet<>(baseDemand);
        if (catalog != null) {
            catalog.virtualTables().values()
                    .forEach(compiled -> demand.addAll(compiled.physicalSourceClosure()));
        }
        // A virtual table whose physical-source closure contains a PARAMETERISED table is refused
        // (ADR-0035 slice 3, until 5b makes a scope travel through §5's paramMap). It cannot be
        // served: metadata has no scope to demand it at, so the vtable would either be fed nothing
        // or be fed whatever scope another session happened to demand — one user's directory
        // appearing in another's aggregate. A log line would be the only evidence, which is why this
        // is an error rather than the silent skip the adapter applies to unscoped demand.
        final Set<String> scopedInputs = new LinkedHashSet<>(demand);
        scopedInputs.retainAll(parameterised);
        scopedInputs.removeAll(baseDemand);
        if (!scopedInputs.isEmpty()) {
            log.error("virtual tables in {} {} read parameterised table(s) {}, which cannot be scoped"
                    + " from metadata — refusing to demand them until a scope can travel through",
                    definition.appId(), definition.version(), scopedInputs);
            demand.removeAll(scopedInputs);
        }
        coordinator.metadataDemand(demand, parameterised);
        log.info("contributed demand for {} source table(s): {}", demand.size(), demand);
    }

    private void reconcile(final VirtualTableCatalog catalog) {
        // The virtual tables that can run, in dependency order: every input is either a registered source
        // table (has a materialized table to tap) or an already-desired upstream virtual table.
        final Map<String, VirtualTableCatalog.Compiled> desired = new LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> {
            if (!compiled.params().isEmpty() || !compiled.scopedInputs().isEmpty()) {
                // A table that declares params is NOT SERVED until slice 5b wires them onto its
                // handle (ADR-0035 §5). Serving it now would be worse than not serving it: the
                // handle carries no params, so `ScopeResolver` takes the declares-no-params path —
                // an empty wire scope resolves to an EMPTY scope with no membership predicate, and
                // every scope resident in the inputs' stores flows to every subscriber. For a
                // `principal` param the injection never happens either, so that is one principal's
                // rows reaching another. Fail-closed until the scope can actually travel.
                // ...or reads something that does. Keying this on `params()` alone left two doors
                // open, both ending in the same place: a LITERAL-pinned input (whose rows still
                // arrive from every scope the shared store holds — the tap filter is slice 5b), and
                // an input param that is not `required` and nothing maps, which for a `principal`
                // param is one principal's rows reaching another. A pipeline that touches a scope
                // is not servable until a scope can travel, whether or not it declares one.
                log.error("virtual table {} declares params or reads {} which do, and cannot be"
                        + " served until a scope travels through its pipeline — refusing to serve"
                        + " it unscoped", id, compiled.scopedInputs());
            } else if (compiled.immediateInputs().stream()
                    .allMatch(input -> tappable(input, catalog, desired))) {
                desired.put(id, compiled);
            } else {
                log.info("virtual table {} has an input with no materialized table — skipped", id);
            }
        });

        if (unchanged(desired)) {
            return;
        }

        // Teardown in REVERSE dependency order; keep a persisting id's prior Running (its output table + its
        // schema) so the rebuild can reuse the table when the schema is unchanged.
        final List<String> teardownOrder = new ArrayList<>(running.keySet());
        Collections.reverse(teardownOrder);
        final Map<String, Running> retained = new LinkedHashMap<>();
        for (final String id : teardownOrder) {
            final Running current = running.get(id);
            current.table().close(); // closes its input taps
            if (desired.containsKey(id)) {
                retained.put(id, current);
            } else {
                unserve(id);
            }
        }
        running.clear();

        // Rebuild in dependency order (an upstream output exists + is seeded before a downstream taps it).
        desired.forEach((id, compiled) -> {
            try {
                instantiate(id, compiled, catalog, desired, retained.get(id));
            } catch (final RuntimeException e) {
                // The catalog already validated + compiled this spec, so a build/subscribe failure here is
                // unexpected — isolate it so one bad virtual table can't abort the whole reconcile and leave a
                // partial running set. VirtualTable.instantiate rolls back its own partial taps; drop any stale
                // handle so the table is unserved. A dependent that taps this now-missing output throws here
                // too and is skipped the same way (its input tap resolves to null).
                unserve(id);
                log.warn("could not instantiate virtual table {}; skipping it: {}", id, e.toString());
            }
        });
    }

    /**
     * Stop serving a table id, and DROP the subscriptions attached to it.
     *
     * <p>Removing the handle is not enough on its own: a live subscriber holds the detached
     * {@link MaterializedTable} and keeps the last rows it saw, forever, with no delta and no error
     * — a panel that looks fine and is frozen on data whose table no longer exists. The
     * schema-change path has always fenced its subscribers (#45); every other way a table stops
     * being served had not, and slice 5a's params refusal made that reachable on purpose.
     *
     * <p>An EMPTY schema is the terminal form of the same signal: it differs from any schema a
     * subscriber can have captured, so every one of them is STALE-rejected and re-subscribes — to
     * an unknown table, which is the honest answer.
     */
    private void unserve(final String id) {
        tables.remove(id);
        try {
            invalidator.schemaChanged(id, Map.of());
        } catch (final RuntimeException e) {
            // Removing the handle is the half that must not be undone. The production invalidator
            // hands each session to a pool, and a pool rejects after `SessionManager.shutdown` —
            // which would otherwise propagate out of here and abort the reconcile MID-TEARDOWN,
            // leaving `running` cleared and `tables` half-populated over a notification failure.
            log.warn("could not fence subscribers of unserved virtual table {}: {}", id, e.toString());
        }
    }

    private void instantiate(final String id, final VirtualTableCatalog.Compiled compiled,
            final VirtualTableCatalog catalog, final Map<String, VirtualTableCatalog.Compiled> desired,
            final Running retained) {
        // Reuse the prior output table ONLY when the announced schema is byte-identical (same columns, types,
        // and order): a persisting id then keeps its live subscribers attached — they converge via the reseed
        // diff, not stranded. A schema CHANGE gets a FRESH table so no live subscriber keeps receiving rows under the
        // stale schema it captured at subscribe time (its SUBSCRIBE_UPDATE filters would also compile against
        // stale fields); those subscribers stall on the now-detached table until they re-subscribe. Proactively
        // dropping / re-subscribing them on a schema change is the tracked subscription-layer follow-up (#45).
        final boolean reuse = retained != null
                && sameSchema(retained.compiled().outputSchema(), compiled.outputSchema());
        final MaterializedTable output = reuse ? retained.output() : new MaterializedTable(id);
        final Map<String, Map<String, FieldType>> inputSchemas = new LinkedHashMap<>();
        for (final String input : compiled.immediateInputs()) {
            inputSchemas.put(input, schemaOf(input, catalog, desired));
        }
        // Consume each input via a tap of its materialized table: the tap delivers a consistent snapshot then
        // the live, self-healing stream. The VirtualTable closes these taps on close().
        final VirtualTable.SourceSubscriber subscriber = (tableId, onDelta) ->
                tables.get(tableId).table().tap(onDelta::accept);
        final VirtualTable table;
        if (reuse) {
            // Reuse the output table but reseed it ATOMICALLY: the rebuild buffers into the table's shadow and
            // lands as one minimal diff at commit — the row state and every tap see old-then-new, no half-built
            // intermediate (a join's left rows before its right tap replays) and no Clear churn (the view-frame
            // caveat is on MaterializedTable#beginReseed). try-with-resources aborts the reseed if instantiate
            // throws (the reconcile loop then drops the id).
            try (MaterializedTable.ReseedSession session = output.beginReseed()) {
                table = VirtualTable.instantiate(compiled.spec(), inputSchemas, subscriber, output::apply);
                session.commit();
            }
        } else {
            table = VirtualTable.instantiate(compiled.spec(), inputSchemas, subscriber, output::apply);
        }
        tables.put(id, new TableHandle(output, columns(compiled.outputSchema())));
        running.put(id, new Running(compiled, output, table));
        if (retained != null && !reuse) {
            // A persisting id whose OUTPUT SCHEMA changed: the fresh table (registered above) has a different
            // schema than live subscribers captured, and they're stranded on the now-detached old table —
            // fence + STALE-reject them so they re-subscribe to the new schema (#45). Invalidate AFTER the
            // fresh handle is registered so a racing re-subscribe attaches to the new table (and, carrying the
            // new schema, is not itself invalidated).
            invalidator.schemaChanged(id, compiled.outputSchema());
        }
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

    /** The served-schema contract is the ordered {@code column → type} map; reuse needs it byte-identical. */
    private static boolean sameSchema(final Map<String, FieldType> before, final Map<String, FieldType> after) {
        return before.equals(after) && List.copyOf(before.keySet()).equals(List.copyOf(after.keySet()));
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
