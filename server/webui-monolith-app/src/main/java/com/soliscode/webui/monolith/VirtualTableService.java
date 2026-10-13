package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.ScopeValues;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.monolith.MarketDataBackend.TableHandle;
import com.soliscode.webui.protocol.v1.ColumnSchema;
import com.soliscode.webui.protocol.v1.ColumnType;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.vtable.FilterOperator;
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
    /**
     * What a scope on each served table currently MEANS, and a counter that changes whenever any of
     * it does. Volatile because the subscribe path reads it from a session thread while a metadata
     * thread replaces it; the generation is what makes a read that lost the race detectable rather
     * than merely unlucky (ADR-0035 §5, slice 5b).
     */
    private volatile Activation activation = Activation.EMPTY;
    /**
     * A SEQLOCK over the served handles: EVEN when they are settled, ODD while they are being
     * mutated (ADR-0035 §5, slice 5b).
     *
     * <p>A counter that merely changed at both edges of the window was not enough, and the reason is
     * worth keeping: a subscribe STARTING INSIDE the window samples the opened value, reads a handle
     * that is still the old one, and commits before the closing bump — same value, check passes,
     * stale handle installed. The parity is what makes that impossible. A reader that captures an
     * ODD value knows the world is mid-change and may not commit at all; a reader that captures an
     * EVEN value and still sees it at commit knows no mutation intervened, because any would have
     * left it at least two higher.
     */
    private volatile long generation;
    private final Set<String> baseDemand;
    /** The served tables that declare params (ADR-0035) — never demanded unscoped. */
    private final Set<String> parameterised;
    private final SchemaChangeInvalidator invalidator;
    /** Told when an activation has finished, so live subscriptions can re-read what they now mean. */
    private volatile Runnable dataStateReassert = () -> { };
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

    /**
     * Everything the send path needs from ONE activation, published as ONE reference.
     *
     * <p>Two facts computed from one document — what a scope MEANS, and which physical tables
     * MATERIALISE — and the compiled catalog they come from is discarded once {@code onActivated}
     * returns. Published as two volatile fields they are not a snapshot: a send landing between two
     * activations can pair route set A with classification B, and a torn read here is not a stale
     * answer but a wrong one that stands until something else moves. That is the defect
     * {@code DemandCoordinator.Contribution} was introduced to refuse, and this is the same shape.
     *
     * @param contract what a scope on each served virtual table means
     * @param feeds    physical table id → its declared feed; absent means "not a source table in
     *                 this document", which is UNKNOWN to a reader and not "push"
     */
    record Activation(VirtualScopeContract contract, Map<String, DeclaredFeed> feeds) {

        static final Activation EMPTY = new Activation(VirtualScopeContract.EMPTY, Map.of());

        Activation {
            feeds = Map.copyOf(feeds);
        }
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

    /**
     * Keep the virtual tables that are already running, and say so.
     *
     * <p>Reached two ways that must behave identically: a document that will not read as JSON, and a
     * catalog with any refused table. Both are unpublishable — {@code validateVirtualTables} runs
     * this same parser on this same string immediately before {@code repository.publish}, and the
     * repository stores the JSON verbatim — so this is defence in depth rather than a live path. What
     * it defends against is a non-deterministic failure silently tearing down tables that are
     * serving, which is why it keeps them rather than reconciling whatever did compile.
     */
    private void keepPreviousTables(final AppDefinition definition, final String reason) {
        activation = new Activation(activation.contract(), feedsOrKeep(definition));
        contributeDemand(definition, null);
        log.error("could not compile virtual tables for {} {} — keeping the {} already served; "
                        + "this should be unreachable after the publish gate: {}",
                definition.appId(), definition.version(),
                activation.contract().byTable().size(), reason);
        dataStateReassert.run();
    }

    @Override
    public synchronized void onActivated(final AppDefinition definition) {
        final VirtualTableCatalog catalog;
        final Map<String, DeclaredFeed> feeds;
        try {
            final JsonNode root = MAPPER.readTree(definition.json());
            // BEFORE the compile, and published even if it refuses. The classification describes
            // PHYSICAL tables, which `MetadataSourceReconciler` adopts on every activation whatever
            // this catalog does — so tying it to a successful compile means one broken pipeline
            // silences `SUB_STATE` for every ordinary pull table in the app, and a client that was
            // never told renders the default, which is "complete", over truncated rows.
            feeds = VirtualTableSpecParser.sourceFeeds(root);
            catalog = VirtualTableSpecParser.parse(root);
        } catch (final JsonProcessingException | RuntimeException e) {
            keepPreviousTables(definition, e.getMessage());
            return;
        }
        if (!catalog.refusals().isEmpty()) {
            // SAME path as a catalog that would not parse at all, and that identity is the point.
            // Before #188 a per-table compile failure THREW, so it landed in the catch above and the
            // running tables were kept. Recording refusals instead made `parse` return normally, and
            // reconciling the compiled SUBSET would partial-activate — unserving a table that is
            // running, for a document the publish gate says cannot exist. That silently retired the
            // defence-in-depth this branch exists to provide, which the review caught: the branch's
            // own comment names a non-deterministic parser failure as the case to survive, and a
            // per-table failure is exactly how that would now present.
            keepPreviousTables(definition, String.join("; ", catalog.refusals().values()));
            return;
        }
        // ONE activation snapshot (ADR-0035 §5, slice 5b): serving and demand come from the SAME
        // parse. They used to be two listeners parsing the same document independently — the drift
        // shape this issue has paid for repeatedly, and the reason a handle could exist while the
        // demand contribution described a different set of tables. Serve first, then contribute:
        // demand is a statement about what the served set needs, so it cannot be computed before
        // the served set is known.
        reconcile(catalog, feeds);
        contributeDemand(definition, catalog);
        // LAST STATEMENT OF THE SUCCESS PATH. What this placement buys is exact: a fresh contract
        // and a fresh served set, with the seqlock closed. It does NOT buy fresh scope STATES — the
        // host adopts demand on its router's next poll — and it does not need to: an absent or
        // UNREAD scope says nothing, and the first read of every newly-opened scope moves the state
        // and wakes (slice 5c-i). The parse-failure exit above owes no re-assert, because it leaves
        // the previous contract AND the previous classification standing, so nothing a subscription
        // reads has changed — except the feed classification, which is published on BOTH paths and
        // is why that exit re-asserts too.
        dataStateReassert.run();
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
        // THREE BUCKETS (ADR-0035 §5, slice 5b), cut by one question: is anything still a `ref`
        // after composing the whole chain?
        //
        //  1. an UNSCOPED physical table in a served table's closure — demanded unscoped, as always;
        //  2. a physical scope that resolves ENTIRELY to literals — demanded at that fixed scope.
        //     Nothing else ever will: a table whose inputs are all pinned declares no params, so no
        //     subscription carries a scope for it, and without this its inputs are never fed;
        //  3. anything with a `ref` left — subscription demand only, because metadata has no value
        //     to put in it.
        //
        // Slice 3 dropped the WHOLE closure when it contained any parameterised table. That was
        // right while no scope could travel; now it narrows to exactly bucket 3, and the reason it
        // was an error rather than a silent skip still holds for what remains — a table demanded
        // unscoped would be fed whatever scope another session happened to ask for.
        final VirtualScopeContract current = activation.contract();
        final Set<TableScope> fixed = current.fixedScopes();
        final Set<String> fixedTables = new LinkedHashSet<>();
        fixed.forEach(scope -> fixedTables.add(scope.tableId()));
        // A parameterised table is never demanded UNSCOPED — and that rule is the COORDINATOR's,
        // which already skips one when it builds the published set. Enforcing it a second time here
        // would be two implementations of one rule, and this issue has paid for that shape more than
        // once; whichever bucket such a table lands in, it reaches the wire as a scoped entry or not
        // at all.
        //
        // What is computed here is for the LOG, which is the one place the buckets differ usefully:
        // "waiting for a subscription" and "demanded at a fixed scope" read very differently to
        // someone wondering why a table is empty.
        final Set<String> awaitingSubscription = new LinkedHashSet<>(demand);
        awaitingSubscription.retainAll(parameterised);
        awaitingSubscription.removeAll(baseDemand);
        awaitingSubscription.removeAll(fixedTables);
        if (!awaitingSubscription.isEmpty()) {
            log.info("virtual tables in {} {} read parameterised table(s) {} through a param a"
                    + " subscription supplies — demanded from subscriptions, not from metadata",
                    definition.appId(), definition.version(), awaitingSubscription);
        }
        // The served set is captured as an IMMUTABLE SNAPSHOT here, not read from `running` when
        // the translator runs. `running` is a plain map mutated under this service's monitor, while
        // the translator runs on the coordinator's thread — a session's scope change publishes
        // demand without touching this class's lock at all. Reading it there is a data race, and on
        // a LinkedHashMap a race is not a stale answer, it is an arbitrary one.
        final Set<String> servedVirtual = Set.copyOf(current.byTable().keySet());
        // Everything served that is NOT one of this activation's virtual tables — i.e. the source
        // tables. A subscription to one of those already holds a scope the adapter understands.
        final Set<String> physicalTables = new LinkedHashSet<>(tables.keySet());
        physicalTables.removeAll(servedVirtual);
        coordinator.metadataDemand(demand, parameterised, fixed,
                scope -> translated(current, servedVirtual, Set.copyOf(physicalTables), scope));
        log.info("contributed demand for {} unscoped source table(s) {} and {} fixed scope(s): {}",
                demand.size(), demand, fixed.size(), fixed);
    }

    /**
     * A session's held scope, as the PHYSICAL scopes it implies.
     *
     * <p>Identity for a physical table — a subscription to one already holds the scope an adapter
     * understands. For a VIRTUAL table it is the composed mapping, so a virtual table's id never
     * reaches a published demand set; and a scope on a table this activation no longer serves
     * expands to NOTHING, which retracts its demand rather than leaving it standing.
     */
    private static Set<TableScope> translated(final VirtualScopeContract current,
            final Set<String> servedVirtual, final Set<String> physicalTables,
            final TableScope scope) {
        if (physicalTables.contains(scope.tableId())) {
            return Set.of(scope);   // a subscription to a source already holds the adapter's scope
        }
        if (!servedVirtual.contains(scope.tableId())) {
            // Neither a source nor a virtual table this activation serves: a session still holding a
            // scope for one that was just unserved, whose fence has not reached it yet. Identity
            // here would REPUBLISH a virtual table id no adapter has heard of, and keep demanding
            // it. Expanding to nothing retracts it, which is what unserving it meant.
            return Set.of();
        }
        return current.physicalScopes(scope.tableId(), scope.params());
    }

    private void reconcile(final VirtualTableCatalog catalog,
            final Map<String, DeclaredFeed> feeds) {
        // The virtual tables that can run, in dependency order: every input is either a registered source
        // table (has a materialized table to tap) or an already-desired upstream virtual table.
        final Map<String, VirtualTableCatalog.Compiled> desired = new LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> {
            if (compiled.immediateInputs().stream()
                    .allMatch(input -> tappable(input, catalog, desired))) {
                desired.put(id, compiled);
            } else {
                log.info("virtual table {} has an input with no materialized table — skipped", id);
            }
        });


        // ONE WINDOW, whichever way this goes. The generation is a SEQLOCK over what a subscribe
        // reads — the served handles AND the contract — and both exits below change one of them:
        // the rebuild replaces handles, and the "nothing compiled differently" exit can still
        // replace the contract, because that also reads each target's own declaration and those
        // live outside `Compiled`. A reader spanning either must be refused, so there is one pair
        // of edges rather than a pair per path and a rule about which needs them.
        //
        // CLOSED IN A FINALLY. A parity invariant with a path that can skip its closing edge is
        // worse than no invariant: the counter stays odd, `settledAt` is false forever, and every
        // subscription from then on — to any table, scoped or not — is refused.
        generation++;
        try {
            if (unchanged(desired)) {
                republishContract(feeds, desired, activation.contract());
                return;
            }
            // WHICH tables may NOT keep their output table (#233), computed BEFORE the teardown clears
            // `running`, because it needs the OLD graph as well as the new one.
            final Set<String> inputsMoved = tablesWhoseInputsMoved(desired);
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

            final VirtualScopeContract previous = activation.contract();
            // Rebuild in dependency order (an upstream output exists + is seeded before a downstream taps it).
            desired.forEach((id, compiled) -> {
                try {
                    instantiate(id, compiled, catalog, desired, retained.get(id),
                            inputsMoved.contains(id));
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
        republishContract(feeds, desired, previous);
        } finally {
            generation++;   // EVEN again: settled, and two higher than any reader that spanned this
        }
    }

    /**
     * Publish what a scope on each served table now means, and fence anyone who agreed to something
     * else.
     *
     * <p>A SCOPE CONTRACT change is not a schema change and the two do not imply each other: a
     * `paramMap`, a target's `values`/`pattern`, a provenance or a param declaration can all change
     * while the output schema stays byte-identical. Translated demand does not pass back through the
     * source-side resolver, so a subscription that validated against the old contract would keep
     * running against the new one — including one the new contract would now refuse.
     *
     * <p>Published AFTER every handle is in place, so a subscribe that reads it finds the tables it
     * describes. A subscribe that read the OLD one and commits after this is caught by the
     * generation, which is the half this cannot do alone.
     */
    private void republishContract(final Map<String, DeclaredFeed> feeds,
            final Map<String, VirtualTableCatalog.Compiled> desired,
            final VirtualScopeContract previous) {
        final Set<String> physical = new LinkedHashSet<>(tables.keySet());
        physical.removeAll(desired.keySet());
        final VirtualScopeContract fresh =
                VirtualScopeContract.compose(desired, paramsOf(desired), physical);
        final Set<String> changed = new LinkedHashSet<>(fresh.byTable().keySet());
        changed.addAll(previous.byTable().keySet());
        changed.removeIf(id -> fresh.of(id).equals(previous.of(id)));
        // ONE assignment, so the contract and the classification can never be read out of step.
        activation = new Activation(fresh, feeds);
        if (!changed.isEmpty()) {
            // NOT a bump: the parity is the invariant, and a lone increment here would leave the
            // counter odd — permanently un-committable — or, on the unchanged path, flip it odd
            // with no closing edge. The callers own the edges; this only fences.
            //
            // An EMPTY schema fences every subscriber of that table, whatever schema it captured —
            // the terminal form of the schema-change signal, reused because the answer is the same:
            // re-subscribe and find out what the table means now.
            changed.forEach(id -> {
                log.info("scope contract changed for virtual table {} — fencing its subscribers", id);
                invalidator.schemaChanged(id, Map.of());
            });
        }
    }

    /**
     * Set the activation re-assert (ADR-0035 slice 5c-ii).
     *
     * <p>A SETTER rather than a constructor argument, and it costs nothing: this listener is
     * reconciled synchronously at registration, before the session manager exists, so an activation
     * that ran at boot has no session to re-assert to. Wired between construction and
     * {@code subscribe}, there is no window in which an activation could miss it.
     */
    void onActivationComplete(final Runnable reassert) {
        this.dataStateReassert = reassert;
    }

    /** What a scope on {@code tableId} means right now, for the subscribe path to validate against. */
    VirtualScopeContract contract() {
        return activation.contract();
    }

    /** This activation's whole published value — the contract AND the feed classification. */
    Activation activation() {
        return activation;
    }

    /** Changes whenever any served table's scope contract does; captured and re-checked at commit. */
    long generation() {
        return generation;
    }

    /**
     * The rows a literal-pinned input may contribute, or null when nothing about it is pinned.
     *
     * <p>Read from the compiled MAPPING, never from {@code compiled.params()}: a table that pins
     * every input to a literal declares no params of its own and still needs every filter. And it
     * narrows on the literal COMPONENTS of a mapping, not only on wholly-literal inputs — for
     * {@code {tenant: literal, dir: ref}} it filters `tenant`, because the subscription's own
     * predicate narrows on the VIRTUAL table's params and `tenant` is not one of them.
     */
    private static Predicate<FieldMap> pinnedRows(final VirtualTableCatalog.Compiled compiled,
            final String input, final Function<String, List<ScopeParam>> paramsOf) {
        final Map<String, String> columnOf = new LinkedHashMap<>();
        paramsOf.apply(input).forEach(param -> columnOf.put(param.id(), param.column()));
        final Map<String, Object> byColumn = new LinkedHashMap<>();
        compiled.scopes().byInput().getOrDefault(input, Map.of()).forEach((paramId, supplied) -> {
            if (supplied.literal() == null) {
                return;
            }
            final String column = columnOf.get(paramId);
            if (column == null) {
                // A pin whose column cannot be resolved must not degrade to NO FILTER: that is the
                // fail-open direction, and it would serve every scope in the input's store under a
                // table whose subscribers have nothing to narrow on. Throwing unserves this one
                // table (instantiate isolates it) instead.
                throw new IllegalStateException("cannot pin '" + input + "' param '" + paramId
                        + "': the input declares no such param, so its column is unknown");
            }
            byColumn.put(column, supplied.literal());
        });
        if (byColumn.isEmpty()) {
            return null;
        }
        // ScopeValues, not Objects.equals (#186). The pin is coerced through `coerce`, so it is
        // CANONICAL, while the rows arriving at this port carry the source's own scale — leaving this
        // site on equals would drop every row of a decimal-pinned table while the ingest path agreed,
        // which is the hardest version of this bug to find.
        return row -> byColumn.entrySet().stream()
                .allMatch(pin -> ScopeValues.matches(row.get(pin.getKey()), pin.getValue()));
    }

    /** The document's declared feeds, or the ones already published when it will not even parse. */
    private Map<String, DeclaredFeed> feedsOrKeep(final AppDefinition definition) {
        try {
            return VirtualTableSpecParser.sourceFeeds(MAPPER.readTree(definition.json()));
        } catch (final JsonProcessingException | RuntimeException e) {
            return activation.feeds();
        }
    }

    /**
     * Any table's declared params: a served handle carries them, and a virtual table about to be
     * served carries them on its compiled form. One lookup, because the prefilter and the contract
     * both have to agree with the resolver about what an input's params ARE.
     */
    private Function<String, List<ScopeParam>> paramsOf(
            final Map<String, VirtualTableCatalog.Compiled> desired) {
        return table -> {
            final TableHandle handle = tables.get(table);
            if (handle != null && !handle.params().isEmpty()) {
                return handle.params();
            }
            final VirtualTableCatalog.Compiled compiled = desired.get(table);
            return compiled == null ? List.of() : compiled.params();
        };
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
            final Running retained, final boolean inputsMoved) {
        // Reuse the prior output table ONLY when the announced schema is byte-identical (same columns, types,
        // and order): a persisting id then keeps its live subscribers attached — they converge via the reseed
        // diff, not stranded. A schema CHANGE gets a FRESH table so no live subscriber keeps receiving rows under the
        // stale schema it captured at subscribe time (its SUBSCRIBE_UPDATE filters would also compile against
        // stale fields); those subscribers stall on the now-detached table until they re-subscribe. Proactively
        // dropping / re-subscribing them on a schema change is the tracked subscription-layer follow-up (#45).
        // ...and ONLY when this table reads the same set of tables it read before (#233). Reuse keeps
        // live subscribers attached and converges them with the reseed diff — so on a re-point the diff
        // delivers rows from the NEW inputs to subscriptions admitted against the OLD ones, into their
        // conflation buffers, where a timer flush can send them before any re-authorization has run. No
        // sweep can close that: it is pooled, and this reseed has already committed. A FRESH table is the
        // structural answer — the old subscribers are detached and receive nothing from the new inputs at
        // all — and it is the mechanism a schema change already relies on.
        //
        // "Reads the same set" means the SET the role gate authorizes over AND what each member of it
        // compiles to — see `tablesWhoseInputsMoved`. Two drafts were narrower and both were wrong the
        // same way: the physical closure misses a re-point at a wider intermediate over the same source,
        // and the id set alone misses that intermediate WIDENING under its own id.
        //
        // The cost, stated rather than finessed: a cosmetic RENAME of an intermediate changes this set
        // too, so it fences the subscribers of the table above — the blip
        // `renamingAnIntermediateIsNotAContractChange` was installed to avoid, at the seam it governs
        // (the contract comparison, which this does not touch). Distinguishing a rename from a re-point
        // needs the inputs' REQUIREMENTS, which lives in the authorizer's index, and the containment of a
        // disclosure is not a thing to make conditional on cross-component ordering. One extra
        // re-subscribe on a republish, and nothing republishes in production.
        final boolean reuse = retained != null && !inputsMoved
                && sameSchema(retained.compiled().outputSchema(), compiled.outputSchema());
        final MaterializedTable output = reuse ? retained.output() : new MaterializedTable(id);
        final Map<String, Map<String, FieldType>> inputSchemas = new LinkedHashMap<>();
        for (final String input : compiled.immediateInputs()) {
            inputSchemas.put(input, schemaOf(input, catalog, desired));
        }
        // Consume each input via a tap of its materialized table: the tap delivers a consistent snapshot then
        // the live, self-healing stream. The VirtualTable closes these taps on close().
        final VirtualTable.SourceSubscriber subscriber = (tableId, onDelta) -> {
            final Predicate<FieldMap> pinned = pinnedRows(compiled, tableId, paramsOf(desired));
            if (pinned == null) {
                return tables.get(tableId).table().tap(onDelta::accept);
            }
            // A LITERAL-pinned input is filtered AT THE PORT: demand asks for the literal's scope,
            // but one store holds every scope anyone demanded, so without this the pipeline consumes
            // rows from a scope this table was never pinned to. A `ref`-mapped input needs no filter
            // — every demanded scope flows through carrying its columns and the per-subscription
            // predicate narrows at the end, which is sound only because slice 5a's carrier rules
            // hold. FilterOperator, not a bare predicate: a tap carries `Patch` (changed fields
            // only) and `Delete` (no fields at all), so testing the delta would drop every update
            // that does not mention the pinned column and pass every delete. It materialises the
            // full row and tracks the passing keys. Fresh per INSTANCE, so a rebuild re-taps and
            // rebuilds its key set from the new snapshot; a direct subscriber to the same
            // MaterializedTable shares the table and never the filter.
            final FilterOperator port = new FilterOperator(pinned);
            return tables.get(tableId).table().tap(delta -> port.apply(delta, onDelta::accept));
        };
        // ARM THE FENCE BEFORE ANY ROW CAN ENTER (#242), and in BOTH paths below, so there is no
        // window in which a scoped output table holds rows nothing demanded.
        //
        // The reuse path is the one that was broken: `output` keeps the PREVIOUS activation's
        // `paramColumns` and demanded set, and reuse does not consider whether the params changed. A
        // table republished from scoped to unscoped therefore reseeded through its old fence —
        // `undemanded` dropped every reseed upsert, `commit()` installed an empty shadow, and the
        // table came back EMPTY. Clearing the fence afterwards, when the next demand publish reaches
        // `tellStoresWhatIsDemanded`, is too late: the rows are already gone. That is the project's
        // latch rule (#229/#231/#232) — arm the guard before the state it protects — and getting the
        // release right while leaving the arm late is how this arrived as a review Blocker.
        //
        // Without a coordinator (the test constructors) nothing ever arms a fence, so there is no
        // stale one to correct and the table is left alone rather than fenced against everything.
        //
        // NOTE the contribution here is still the PREVIOUS activation's: `reconcile` runs before
        // `coordinator.metadataDemand(...)`, deliberately, because demand is a statement about what
        // the served set needs and cannot be computed before the served set is known. That is safe
        // for this call, and by enumeration rather than by luck — every entry in
        // `currentStoreDemand()` that can carry THIS table's id comes from `bySession`, which is
        // activation-independent:
        //
        //   fixedScopes          physical only; `metadataDemand` is given
        //                        `tables.keySet() - servedVirtual`, so a virtual id is never in it
        //   the unscoped loop    iterates `current.tables()`, the same physical set
        //   the translated arm   expands a held scope to the PHYSICAL scopes it implies, and is
        //                        documented on `currentDemand()` as the reason a virtual id can
        //                        never leak into a demand set
        //   bySession            the one that does name it, untranslated, and unaffected by which
        //                        activation is current
        //
        // So a stale contribution cannot mis-arm a virtual output table's own fence. A source table's
        // fence does depend on the translated arm, and is not armed here — only `output` is.
        if (coordinator != null) {
            MarketDataBackend.armStoreFence(output, id, compiled.params(),
                    coordinator.currentStoreDemand());
        }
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
        // The handle carries the params in the SAME put that makes the table reachable. A handle
        // published without them makes `ScopeResolver` take its declares-no-params path — an empty
        // scope, no membership predicate, and every demanded scope reaching every subscriber. That
        // is what slice 5a refused to serve at all rather than risk, and attaching them afterwards
        // would re-open exactly the window the refusal existed to close.
        tables.put(id, new TableHandle(output, columns(compiled.outputSchema()), compiled.params()));
        running.put(id, new Running(compiled, output, table));
        if (retained != null && !reuse) {
            // A persisting id that got a FRESH table: its live subscribers are stranded on the now-detached
            // old one — fence + STALE-reject them so they re-subscribe (#45). Invalidate AFTER the fresh
            // handle is registered so a racing re-subscribe attaches to the new table.
            //
            // WHICH schema to announce is the difference between dropping them and dropping nobody. For a
            // schema change, the new schema does it: the per-session check drops a subscription whose
            // CAPTURED schema differs, and a sub that already re-subscribed to the fresh table carries the
            // new one and is correctly left alone. For a re-point (#233) the schema is UNCHANGED, so that
            // same compare would drop nobody and leave every subscriber silently stalled on a dead table.
            // The empty schema is the "every subscriber of this id" convention `unserve` uses, and it is
            // what this case needs. Its cost, named: a re-subscribe racing this fence carries a non-empty
            // schema too, so it can be dropped once as well — self-correcting, one extra re-subscribe, and
            // only on a republish.
            invalidator.schemaChanged(id, inputsMoved ? Map.of() : compiled.outputSchema());
        }
        log.info("virtual table instantiated + served: {} over {}", id, compiled.immediateInputs());
    }

    /**
     * The persisting ids that may NOT keep their output table: the ones whose INPUT PIPELINE moved (#233).
     *
     * <p>Two things have to match for a table to keep the output its live subscribers are attached to:
     * the SET of tables it reads, and what each of those tables COMPILES TO. The set alone is not enough,
     * and the counter-example is the one the third review round found: an intermediate can go from
     * {@code filter(qty > 1000)} to {@code filter(qty > 0)} under the same id, so the set is identical
     * while the rows reaching the table above it widen — which is exactly what an author gating the wider
     * form is withholding. Comparing the compiled spec of every closure member covers that, and covers a
     * changed id, an inserted or removed intermediate and a moved diamond branch with it.
     *
     * <p>The SET comes from the same walk the role gate authorizes over
     * ({@code VirtualScopeContract.inputClosure}) rather than a second implementation of "what does this
     * table read": the set that decides whether a reseed may reach existing subscribers and the set those
     * subscribers are authorized against have to be the same set.
     *
     * <p>What this deliberately does NOT catch is a change to an input's {@code requiredRoles} alone: the
     * pipeline is identical, so the rows a subscriber receives are exactly the rows it was already
     * receiving, and no reseed can disclose anything new. The entitlement that was withdrawn is the
     * post-activation sweep's to act on, and its latency costs only the continued delivery of rows this
     * session has been reading all along.
     *
     * <p>An id absent from {@code running} is new and has no subscribers to protect; one that was skipped
     * by a failed instantiate holds no output to reuse.
     */
    private Set<String> tablesWhoseInputsMoved(final Map<String, VirtualTableCatalog.Compiled> desired) {
        final Map<String, VirtualTableCatalog.Compiled> before = new LinkedHashMap<>();
        running.forEach((id, current) -> before.put(id, current.compiled()));
        final Set<String> moved = new LinkedHashSet<>();
        desired.forEach((id, compiled) -> {
            if (!before.containsKey(id)) {
                return;
            }
            final Set<String> was = VirtualScopeContract.inputClosure(id, before, new LinkedHashSet<>());
            final Set<String> now = VirtualScopeContract.inputClosure(id, desired, new LinkedHashSet<>());
            if (!was.equals(now) || now.stream().anyMatch(member -> recompiled(before, desired, member))) {
                moved.add(id);
            }
        });
        return moved;
    }

    /** Whether a closure member compiles to something else now — a widened predicate, say (#233). */
    private static boolean recompiled(final Map<String, VirtualTableCatalog.Compiled> before,
            final Map<String, VirtualTableCatalog.Compiled> desired, final String member) {
        final VirtualTableCatalog.Compiled was = before.get(member);
        final VirtualTableCatalog.Compiled now = desired.get(member);
        // Present in ONE map is a change of KIND under a stable id — a member that was physical and is
        // now a compiled virtual table, or the reverse — and it is the case the closure-set comparison
        // cannot see, because the id set is identical either way. `top = union(a, b)` keeps the closure
        // `{a, b}` while `a` turns from a source into a view over `b`, and the rows `top` serves are then
        // whatever that view admits. A first draft answered false for both one-null shapes, which made
        // this the one door left open. Absent from BOTH maps is an ordinary physical member: it compiles
        // to nothing, and a source that changed shape is a schema change the reuse rule already refuses.
        if (was == null || now == null) {
            return was != now;   // one of them null, the other not: moved
        }
        return !was.equals(now);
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
