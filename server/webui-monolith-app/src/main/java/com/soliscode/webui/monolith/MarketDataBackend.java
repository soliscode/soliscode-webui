/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.ScopeMembership;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.filesystem.FilesystemPlugin;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.system.SystemInfoPlugin;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.RefreshOutcome;
import com.soliscode.webui.plugin.host.ScopeState;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.view.MaterializedTable;

/**
 * The monolith's data path wired end to end through the {@link DefaultPluginHost plugin host} — the
 * same adapter-side code path the two-tier deployment uses (ADR-0002; plugin-host.md). The host runs
 * the market simulator as a supervised source: it instantiates and supervises the plugin, opens its
 * subscription on bus demand, normalizes emissions onto the in-process transport, and serves snapshots.
 * The UI-server side declares demand for the table and drains the bus into a keyed
 * {@link MaterializedTable} that subscriptions view. One shared source table ({@code prices}); the
 * Metadata Service (M4) replaces the hardcoded table + schema, and discovered jars are MERGED with the
 * classpath-bundled sources (#206) rather than replacing them.
 */
@Component
@DependsOn("resourceAuthorizer")
public final class MarketDataBackend {

    /** The single demo source table id for M1. */
    public static final String TABLE_REF = "prices";

    /**
     * A small, static, deterministic self-referencing tree table (M6.21 hierarchy). It is NOT fed by
     * the simulator — its rows are fixed at startup — so subscription tests can assert flattened order,
     * collapsed totals, and expand without churn. The dev-harness metadata + Playwright e2e build on it.
     */
    public static final String TREE_TABLE_REF = "tree";
    /** The {@code tree} table's parent-reference column (a self-reference into the row-key space). */
    public static final String TREE_PARENT_COLUMN = "parent";

    /**
     * The command-fed order blotter (M7.25 example app): a single self-referential hierarchy table the
     * market simulator serves — order roots ({@code parent=""}) with their executions as children. Unlike
     * {@code tree} it is NOT static: an accepted {@code cmd.order} appends an order + streams fills.
     */
    public static final String BLOTTER_TABLE_REF = "blotter";
    /** The blotter's parent-reference column (a self-reference into the order-key space). */
    public static final String BLOTTER_PARENT_COLUMN = MarketSimulatorPlugin.COL_PARENT;

    private static final String SOURCE_ID = TABLE_REF + "-sim";
    private static final String UI_SERVER_ID = "monolith-ui";
    /** The adapter group whose plugin host runs the demo sources (their data-source `adapterGroup`). */
    private static final String ADAPTER_GROUP = "monolith";

    /**
     * Extra plugins a test asked this backend to preload, registered BEFORE the context starts.
     *
     * <p>A seam. Its original rationale — "there is nowhere else to hang one", because the monolith
     * preloaded a fixed registry rather than discovering jars — stopped being true with #206: a test
     * CAN now introduce a source the way a deployment does, by writing a jar and setting
     * {@code webui.plugins.dir}. The seam stays anyway, because compiling and packaging a jar per test
     * is worse than a list; what changes is that it is a convenience rather than the only option, and
     * {@code PluginDirectoryDiscoveryTest} takes the other route deliberately.
     * What it buys is a test that drives the REAL path — a real plugin, a real materialisation, a
     * real truncation, the real session — rather than one that starts downstream of the wiring and
     * cannot see it break. The bundled definition decides what actually runs; a plugin nobody
     * declares a source for is inert.
     */
    private static final List<DiscoveredPlugin> TEST_PLUGINS = new CopyOnWriteArrayList<>();

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataBackend.class);

    /** Container-instantiated endpoints (not Spring beans) reach the shared backend through this. */
    private static volatile @Nullable MarketDataBackend instance;

    // Subscribable tables by ref → the table + the schema announced in SUBSCRIBED.
    private final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
    /**
     * The CURRENT source health per table — the thing clients are told, rather than the transitions.
     *
     * <p>Two problems collapse into one answer here. Status publishes fan out per session and per
     * subscription on a pool, so two transitions can be delivered out of order and leave a client
     * believing the older one; and a client that subscribes AFTER a transition would never learn the
     * state at all, because only changes were forwarded. Holding the latest and reading it AT SEND
     * TIME makes reordering harmless — every send carries the current fact, whichever order the tasks
     * run in — and gives a new subscription something to be told.
     */
    private final Map<String, TableStatus> latestStatus = new ConcurrentHashMap<>();
    /**
     * Fan-outs actually made (a report that does not move the state makes none).
     *
     * <p>Counted because the suppression cannot be proved from the socket: with it removed, the extra
     * task reads the current status when IT sends, so it can carry the same value as the next real
     * transition and be indistinguishable from it on the wire. Here the decision is observable
     * directly, and in-proc delivery is synchronous, so the count is settled before the publish
     * returns.
     */
    private final AtomicLong statusFanOuts = new AtomicLong();
    private final NotificationGateway notifications;

    private InProcTransport transport;
    private DefaultPluginHost host;
    private CommandService commandService;
    private VirtualTableService virtualTableService;
    private DemandPublisher demandPublisher;
    private DemandCoordinator demandCoordinator;
    // One gap-recovering drain per bus-fed source table (re-snapshots on a detected gap).
    private final List<SourceTableFeed> feeds = new ArrayList<>();
    private final CommandAudit commandAudit;
    private final Environment environment;
    // Injected so Spring initializes it (publishes the bundled metadata) BEFORE this bean starts — the
    // source reconciler subscribed in start() then reconciles the active definition immediately.
    private final MetadataService metadataService;
    /**
     * The plugins in {@code webui.plugins.dir}, read during CONSTRUCTION.
     *
     * <p>In the constructor rather than at the top of {@code start()} so the ordering is structural
     * instead of a comment a later edit can quietly undo — and the first version of this was exactly
     * that comment, with nothing able to tell if the call moved. A refusal now happens during bean
     * instantiation, strictly before {@code start()} allocates the transport, the table feeds, the
     * demand coordinator or the metadata subscription.
     *
     * <p>Spring destroys the beans initialised before a failed one, so failing late is untidy rather
     * than a leak — an earlier draft of this comment overstated it, and cited a per-feed recovery
     * executor that does not exist ({@code SourceTableFeed.DEFAULT_RECOVERY_EXECUTOR} is one static
     * daemon executor shared by every feed). There is still no reason to do the work before refusing.
     */
    private final PluginRegistry discoveredPlugins;

    /**
     * Create the backend and discover the plugins in {@code webui.plugins.dir}; nothing else starts
     * until {@link #start()}.
     *
     * @param notificationGateway where the plugin host's notifications are delivered
     * @param audit the command audit the command router records submissions and outcomes through
     * @param metadata the metadata service, initialised first, whose active definition decides the
     *     served tables
     * @param env the Spring environment, read for {@code webui.plugins.dir} and
     *     {@code webui.limits.refresh-floor-ms}
     * @throws com.soliscode.webui.plugin.host.discovery.PluginLoadException if the configured plugin
     *     directory cannot be loaded as a plugin set
     */
    public MarketDataBackend(final NotificationGateway notificationGateway, final CommandAudit audit,
            final MetadataService metadata, final Environment env) {
        this.notifications = notificationGateway;
        this.commandAudit = audit;
        this.metadataService = metadata;
        this.environment = env;
        this.discoveredPlugins = discoverPlugins(env);
    }

    /**
     * Start the data path: the in-process transport, a feed and table handle for every in-group source
     * table of the active Application Definition, the virtual tables, the plugin host and the command
     * service; then publish this backend through {@link #instance()}.
     *
     * @throws IllegalStateException if no Application Definition is active, or the active one is broken in a
     *     way that deriving its served source tables refuses
     * @throws com.soliscode.webui.plugin.host.discovery.PluginLoadException if a discovered plugin's id clashes
     *     with a bundled plugin's
     */
    @PostConstruct
    public void start() {
        transport = new InProcTransport();
        // The served set is DERIVED from the active Application Definition at startup (demo-system-app.md):
        // every in-group source table gets a feed, a demand entry, and a TableHandle whose schema comes from
        // the metadata columns. Frozen at boot (the ADR-0021/O4 residual); a broken definition throws here,
        // aborting boot, while a legitimately empty in-group set just serves nothing.
        final AppDefinition active = metadataService.active(metadataService.activeAppId())
                .orElseThrow(() -> new IllegalStateException("no active Application Definition at startup"));
        final ServedSourceTables served = ServedSourceTables.derive(active, ADAPTER_GROUP);
        if (served.tables().isEmpty()) {
            LOG.info("active app {} declares no in-group source tables; serving none", active.appId());
        }
        // UI-server side: drain each served table's bus into its materialized table, re-snapshotting on a
        // detected gap (so a virtual table tapping the table self-heals rather than diverging, #45). The
        // in-proc transport never reports a gap, so recovery is inert here — it engages on the two-tier
        // Kafka transport (see SourceTableFeed).
        served.tables().forEach((tableRef, schema) -> {
            final MaterializedTable materialized = new MaterializedTable(tableRef);
            startFeed(tableRef, materialized);
            tables.put(tableRef, new TableHandle(materialized, schema, served.paramsOf(tableRef)));
        });

        // UI-server side: serve the virtual tables and declare demand, BEFORE the source reconciler
        // runs. The demand set is the directly-served sources UNION every virtual table's
        // physical-source closure (#45), recomputed on each activation by the same listener that
        // serves them. Its onActivated fires synchronously here for the active version, declaring the
        // initial demand exactly as the old static call did. At STARTUP the host's demand router is
        // created after this write, so it adopts the demand immediately (the sim opens its
        // subscriptions at start, no poll wait); on a later REPUBLISH the router adopts a demand
        // change on its next poll — a bounded, self-healing window documented on VirtualTableService.

        // The static tree fixture (M6.21) is gated on the active definition declaring it (bound to an
        // out-of-group placeholder source) — its schema follows the declaration, and an app that
        // doesn't declare it (demo-system) doesn't expose it. It is registered HERE, ahead of the
        // activation below, because a virtual table may tap it: every table a pipeline can read has
        // to exist before the listener that serves those pipelines runs.
        final List<ColumnSchema> treeSchema = served.treeSchema();
        if (treeSchema != null) {
            final MaterializedTable treeTable = new MaterializedTable(TREE_TABLE_REF);
            tables.put(TREE_TABLE_REF, new TableHandle(treeTable, treeSchema));
            seedTree(treeTable);
        }

        demandPublisher = transport.demandPublisher(UI_SERVER_ID);
        // ONE writer of demand (ADR-0035): metadata and the live subscriptions are both contributors,
        // because `demand` is a full-set replace per UI server and two writers would clobber.
        demandCoordinator = new DemandCoordinator(demandPublisher, storeHandover(tables));
        final Set<String> parameterised = served.tables().keySet().stream()
                .filter(id -> !served.paramsOf(id).isEmpty()).collect(Collectors.toSet());
        // ONE activation snapshot (ADR-0035 slice 5b): serving and demand from the SAME parse, in one
        // listener. They were two, each parsing the document independently — and a handle could then
        // exist while the demand contribution described a different set of tables. Every table a
        // virtual table can tap is registered ABOVE this point, which is why the tree fixture moved
        // with it. Registered BEFORE the plugin host so the demand router adopts the initial demand
        // at startup rather than on its next poll (the window documented on VirtualTableService).
        virtualTableService = new VirtualTableService(tables, (ref, schema) -> {
            final SessionManager sessions = SessionManager.instance();
            if (sessions != null) {
                sessions.invalidateTableSchema(ref, schema);
            }
        }, demandCoordinator, served.tables().keySet(), parameterised);
        // Wired BETWEEN construction and subscribe, so no activation can land without it. Null-
        // guarded for the same reason the invalidator is: `subscribe` reconciles this listener
        // synchronously, and at boot that happens before any session exists.
        virtualTableService.onActivationComplete(() -> {
            final SessionManager sessions = SessionManager.instance();
            if (sessions != null) {
                // RE-AUTHORIZE FIRST (#233): a republish can re-point a virtual table at a differently
                // gated source, and the contract fence does not catch it (`Table.equals` projects the
                // input set out, and must). Before `publishAllSubStates`, so no sub state is published
                // for a subscription this is about to drop.
                //
                // This sweep must see the NEW rbac policy, and `MetadataService` notifies listeners in
                // REGISTRATION order — which is bean-creation order. Hence the `@DependsOn` on this
                // class: it makes "the authorizer has indexed this definition before the hook below
                // runs" a fact rather than a hope. `ResourceAuthorizer` sweeps too, after indexing, so
                // the answer does not depend on that order being preserved; mutation-testing showed
                // that second sweep changes nothing TODAY, and it is kept because an activation is
                // rare, the sweep is idempotent, and a wrong answer here is a disclosure.
                sessions.reauthorizeAll();
                sessions.publishAllSubStates();
            }
        });
        metadataService.subscribe(virtualTableService);

        // Adapter side: run the bundled sources under the plugin host (supervision + demand-driven ingest +
        // snapshot serving) over a preloaded registry MERGED with any jars discovered at
        // construction (#206): the market simulator and
        // the demo-system OSHI source (inert unless the active metadata declares a soliscode.system
        // dataSource — the ADR-0024 lazy-native invariant keeps this preload native-free).
        final List<DiscoveredPlugin> preloaded = new ArrayList<>(List.of(
                new DiscoveredPlugin(new MarketSimulatorPlugin().descriptor(), MarketSimulatorPlugin.class),
                new DiscoveredPlugin(new SystemInfoPlugin().descriptor(), SystemInfoPlugin.class),
                new DiscoveredPlugin(new FilesystemPlugin().descriptor(), FilesystemPlugin.class)));
        preloaded.addAll(TEST_PLUGINS);
        // MERGE, not loadPlugins(): that method REPLACES the host's registry (DefaultPluginHost:262-264),
        // so calling it after construction would drop every bundled plugin. Bundled first; a pluginId
        // claimed by both sides refuses, naming which side is which.
        host = DefaultPluginHost.create(transport,
                PluginRegistry.merge(PluginRegistry.of(preloaded), discoveredPlugins));
        // Plugin intake: plugin-raised notifications (rate-capped by the host) fan out to entitled sessions.
        host.setNotificationSink(notifications::raiseFromSource);
        // The floor between MANUAL reads of one scope (ADR-0035 slice 4d). Configured rather than
        // derived from the table's cadence, which was wrong in both directions: a manual-only table
        // would get a floor of zero — exactly the table with nothing but a button pointed at its
        // source — and a minute-cadence table would refuse a manual read for a minute, which is when
        // a user most wants one.
        host.setManualRefreshFloor(Duration.ofMillis(
                Math.max(0L, environment.getProperty("webui.limits.refresh-floor-ms", Long.class, 1000L))));
        // A scope's data state (ADR-0035 §4) reaches the sessions reading that scope. The sink
        // carries the ADDRESS of a change; each session reads the current state when it sends, for
        // the reason slice 4b arrived at: a value carried through a fan-out can be delivered out of
        // order, and the client left holding the older one has nothing to correct it.
        host.setScopeStateSink(scope -> {
            final SessionManager sessions = SessionManager.instance();
            if (sessions != null) {
                sessions.publishSubState(scope);
            }
        });
        // Drive the source(s) from metadata (O7, ADR-0021): the reconciler reads the active definition's
        // dataSources for this group and starts `prices-sim` (its config + the prices/blotter tables), and
        // adopts an add / hot-patch / remove on republish. subscribe() reconciles the active version
        // synchronously, so the source starts here — demand is already declared above, so the host opens the
        // simulator subscriptions at start (catch-up) exactly as before. (10k instruments at ~5k updates/sec
        // — the grid v1 load target, doc 14 — now come from the metadata dataSource config.)
        metadataService.subscribe(new MetadataSourceReconciler(host, ADAPTER_GROUP));

        // Command path: the router (UI-server side) + the plugin-host command bridge (adapter side) over the
        // same in-proc bus. The catalog is compiled from the active metadata (the bundled dev-harness defines
        // no commands yet, so it is empty today); re-activation on metadata hot-swap + the SWP COMMAND-frame
        // receive binding are the tracked follow-up.
        commandService = CommandService.forHost(transport, host, commandCatalog(), commandAudit);

        // Action parameters (ADR-0029 §7/§8): bind the servicer BEFORE any session sends WELCOME, since
        // the capability is advertised from whether one is bound. A servicer bound afterwards would
        // leave every already-connected client believing this deployment has no such feature — which it
        // would keep believing, because it never asks again.
        ActionParamsRegistry.bind(
                new PluginActionParamsService(commandService::catalog, host::activePlugin));

        instance = this;
        LOG.info("market data backend started via plugin host: table={} source={}", TABLE_REF, SOURCE_ID);
    }

    /**
     * A table handle together with the generation that was current BEFORE it was read.
     *
     * <p>The ORDER is the whole point, and it lives here so that no caller can get it wrong. A
     * subscription is built from the handle, its params and the contract; the generation has to
     * bracket all of it, so it must be sampled first. Sampling it after the lookup leaves exactly
     * the window it exists to close — an activation in between hands the caller a stale handle
     * under a generation that is still current when it commits, and the check passes.
     *
     * <p>That ordering cannot be expressed as a convention and checked: the race is an activation
     * landing between two statements on another thread, which no test here can place. So it is not
     * a convention — it is one method that returns both, and reversing it is not something a later
     * edit can do by accident.
     */
    record ScopedLookup(long generation, Optional<TableHandle> handle,
            VirtualScopeContract.Table contract) {
    }

    /**
     * The handle for {@code tableRef}, what a scope on it MEANS, and the generation both were read
     * under.
     *
     * <p>All three together for the reason the pair was together already: a caller that reads them
     * separately can be overtaken between the reads, and the check that is supposed to catch that
     * then compares a generation captured before one of them. The contract joined this record
     * rather than being re-read at commit because stamping a FRESH contract on a subscription
     * validated against an older one produces a subscription that can never self-fence — it agreed
     * to A, is recorded as having agreed to B, and every later comparison says "unchanged".
     */
    ScopedLookup lookupForSubscribe(final String tableRef) {
        final long generation = scopeGeneration();
        final VirtualScopeContract current = scopeContract();
        return new ScopedLookup(generation, tableHandle(tableRef), current.of(tableRef));
    }

    /**
     * The handle and contract for a LIVE subscription's table, from ONE stable generation.
     *
     * <p>Null when an activation is in flight or landed across the reads. A SUBSCRIBE_UPDATE
     * rebuilds a scoped predicate from the handle and decides whether the subscription's agreement
     * still holds from the contract — so reading them independently can rebuild from a NEW handle
     * while comparing against an OLD contract, which is precisely the "new-contract predicate on an
     * old-contract subscription" the comparison exists to prevent.
     */
    @Nullable ScopedLookup lookupForUpdate(final String tableRef) {
        final long captured = scopeGeneration();
        if (captured % 2 != 0) {
            return null;
        }
        final VirtualScopeContract current = scopeContract();
        final ScopedLookup read =
                new ScopedLookup(captured, tableHandle(tableRef), current.of(tableRef));
        return settledAt(captured) ? read : null;
    }

    /**
     * What a scope on a served virtual table currently MEANS (ADR-0035 §5, slice 5b).
     *
     * <p>Read at SUBSCRIBE to validate a client's scope against every target it will be carried to —
     * translated demand does not pass back through the source-side resolver, so a virtual param with
     * no constraint feeding a constrained one would widen it.
     */
    VirtualScopeContract scopeContract() {
        return virtualTableService == null
                ? VirtualScopeContract.EMPTY : virtualTableService.contract();
    }

    /**
     * Every physical scope this subscription READS, or null when it reads nothing NAMEABLE.
     *
     * <p>Three answers, not two (ADR-0035 slice 5c-ii). A PHYSICAL table's subscription scope IS the
     * physical scope. A virtual table this activation SERVES translates. And NEITHER — a virtual id
     * no adapter has ever heard of, held by a session whose fence has not landed yet — reads nothing
     * nameable, which is not the same as reading NOTHING: an empty read set is vacuously whole, and
     * telling such a subscription its rows are complete is the fail-open direction.
     *
     * <p>"Served" is decided on the HANDLE as well as the contract, because a virtual table whose
     * instantiate threw is unserved while staying in the desired set — so the contract alone would
     * call it served and hand back routes to a table nothing is publishing.
     *
     * <p>Null is also the answer while an activation is MID-FLIGHT. The generation is a seqlock, and
     * an ODD value means handles are half-replaced and the contract is not yet swapped: a read set
     * derived then describes nothing. Saying nothing is the safe direction, and the re-assert at the
     * end of the activation is what makes the silence temporary. Only the PARITY is consulted — the
     * counter moves on every activation and says nothing about whether any contract changed (#191).
     */
    VirtualScopeContract.@Nullable Reads readsOf(final String tableRef, final TableScope scope) {
        // CAPTURE, READ, RE-CHECK — the seqlock idiom this class already uses for the subscribe
        // path, not a one-sided sample. Sampling the parity and then reading the contract leaves
        // exactly the window the check exists to close: an activation starting between the two is
        // invisible, and the answer describes a half-replaced set of handles. The re-check below
        // compares the captured value with the current one, which is the LOCAL seqlock use — not
        // the misreading in #191, where a generation stamped at SUBSCRIBE is compared against now
        // and every activation makes it stale.
        final long captured = scopeGeneration();
        if (captured % 2 != 0) {
            return null;
        }
        final VirtualScopeContract current = scopeContract();
        if (!current.byTable().containsKey(tableRef)) {
            // A source table — its subscription scope is already the adapter's. A table with no
            // handle at all cannot be subscribed, so this is not the NEITHER case.
            final VirtualScopeContract.Reads own = tables.containsKey(tableRef)
                    ? new VirtualScopeContract.Reads(Set.of(scope), Set.of()) : null;
            return ifSettled(captured, own);
        }
        if (!tables.containsKey(tableRef)) {
            return null;   // in the contract, unserved: NEITHER
        }
        final VirtualScopeContract.Reads reads = current.readsOf(tableRef, scope.params());
        return ifSettled(captured, reads);
    }

    /** {@code value} if nothing intervened since {@code captured} was taken — the seqlock's re-check — else null. */
    private <T> @Nullable T ifSettled(final long captured, final @Nullable T value) {
        return settledAt(captured) ? value : null;
    }

    /**
     * What {@code subscription} should say about its rows, or empty to say NOTHING.
     *
     * <p>The read set is derived ONCE and both the membership test and the value are taken from it,
     * so a contract republished mid-pass cannot match under one and compute under another.
     */
    SubscriptionDataState.DataState subscriptionState(final VirtualScopeContract.@Nullable Reads reads) {
        final Map<String, DeclaredFeed> declared = virtualTableService == null
                ? Map.of() : virtualTableService.activation().feeds();
        return SubscriptionDataState.of(reads,
                table -> Optional.ofNullable(declared.get(table)), this::scopeState);
    }

    /**
     * The served handles' SEQLOCK: EVEN when settled, ODD while an activation is mutating them.
     *
     * <p>EVEN when settled, ODD while an activation is mutating them. Captured before anything a
     * subscription is built from, and re-checked where the binding is installed; {@link #settledAt}
     * is the predicate that goes with it.
     */
    long scopeGeneration() {
        return virtualTableService == null ? 0L : virtualTableService.generation();
    }

    /**
     * Whether a subscription captured at {@code generation} may be installed now.
     *
     * <p>Two conditions, and the parity is the one a plain counter was missing: the value must be
     * UNCHANGED (nothing intervened) and it must be EVEN (the handles were settled when it was
     * taken). A reader that starts inside a mutation window captures the opened, odd value — and
     * without the parity it would find that same value still current a moment later and commit
     * against a handle that was already being replaced.
     */
    boolean settledAt(final long generation) {
        return generation % 2 == 0 && scopeGeneration() == generation;
    }

    /**
     * The handover that makes #242's fix live: what this server demands, told to the stores that hold
     * the rows.
     *
     * <p>A named static rather than a lambda at the construction site, so a test can build exactly what
     * {@code start()} builds. Round 8 of this MR's review found that reverting the wiring to the
     * handover-less constructor left the ENTIRE suite green — every test either injects its own
     * consumer or takes the no-op default — so the one line this MR exists for was pinned by nothing.
     * {@code ReleasedScopeStaleRowTest} now drives this.
     *
     * <p>What is still not pinned by a test is {@code start()}'s single call to it; only a boot-level
     * assertion would cover that, and this MR does not add one.
     *
     * <p>What it does: tell each served table's store which of its scopes are demanded, so it can fence
     * and evict (#242).
     *
     * <p>Called by {@link DemandCoordinator}: widened before it tells the host, then exact afterwards —
     * though not always twice. The exact call is skipped when the publish FAILED, which leaves the
     * stores widened on purpose: the host was not told either, so the fence still matches what it
     * believes it is streaming. (A second skip, for demand moving mid-publish, existed for two review
     * rounds and is gone — the demand mutators are serialised against publishing instead.) So this end
     * is idempotent and does not care which phase it is in, nor whether it sees a pair at all: it hands
     * each table the scopes currently demanded FOR IT, and the store decides.
     *
     * <p>Re-keyed from param ids to row COLUMNS here, with {@code ScopeMembership.byColumn}, because a
     * demand scope names params and a row carries columns. Doing it with the shared helper rather than
     * a fourth private copy is deliberate: the host has this mapping as {@code SourceRuntime.byColumn},
     * #236's entry counter had to mirror its pass-through rule, and a mis-keyed fence DROPS rows —
     * which is the failure {@code aScopeKeyedByTheWrongNameRefusesRowsRatherThanAdmittingThemAll} was
     * written about, arriving on a new path.
     *
     * <p>A table with no demanded scope is still told, with an empty set: that is exactly the release
     * case, and a table nobody mentions is a table whose rows should all be gone.
     */
    static Consumer<Set<TableScope>> storeHandover(final Map<String, TableHandle> served) {
        return demanded -> tellStores(served, demanded);
    }

    /**
     * Which stores get a fence, and with what — the decision, split out from where its inputs come
     * from so it can be tested without booting a backend.
     *
     * <p><strong>Virtual output tables are not fenced here</strong>, and that exclusion is the whole of
     * this method's subtlety. #242 is a defect of a SOURCE table: two stores hold one source's rows and
     * only the host's {@code LastValueCache} evicted by scope, so the UI store kept serving a released
     * scope and a re-subscribe was seeded from it. A derived table has no second copy of a SOURCE's
     * rows, so it has no instance of that defect — which is not the same as being demand-minimal, and
     * the paragraph below says where it is not.
     *
     * <p>Fencing them was tried, three review rounds running, and each round found the same hole from a
     * different angle. The general form: such a fence can only be armed from scopes held against the
     * table's OWN id, so until a session subscribes to it nothing is demanded and the fence refuses
     * everything — and nothing repopulates it, because {@code MaterializedTable.tap()} replays rows only
     * at attach and {@code scopeDemand} only evicts, never backfills. Subscribing to {@code big{/a}} and
     * later to {@code big{/b}} is then permanently empty for {@code /b} whenever a direct subscriber
     * already holds {@code files{dir=/b}} open, because the published physical demand does not change
     * and the host has no reason to resend anything.
     *
     * <p>What is claimed instead, and no more than this: virtual operators retract a stale contribution
     * when their live input state retracts — a source table's eviction enqueues a
     * {@code RecordDelta.Delete} to every tap, which is the path virtual tables already depend on for
     * every other reason a row leaves a source. A virtual output store is NOT guaranteed to hold only
     * currently-demanded scopes: a left-outer join whose RIGHT side is the scoped one keeps its left row
     * ({@code JoinOperator.onRightDelete} re-emits it unenriched), and a union can fall back to another
     * live contributor. Those rows are not stale, since the contributor driving them is live, but they
     * are not demand-minimal either — which is the follow-up issue, not this one.
     */
    static void tellStores(final Map<String, TableHandle> served, final Set<TableScope> demanded) {
        served.forEach((tableRef, handle) -> {
            if (handle.derived()) {
                return;
            }
            // CONTAINED PER TABLE, so a throw on table 1 of N cannot leave tables 2..N un-narrowed
            // after the host has been told the narrower set — a released scope retained with nothing
            // streaming it, which is #242 verbatim. Found by round 8 of this MR's review.
            //
            // NEAR-DEAD NOW, and worth saying so rather than letting it read as load-bearing: the
            // throw it was written for was a view rejecting an eviction, and `scopeDemand` contains
            // that per view itself since round 10. What can still reach here is a malformed argument
            // (`List.copyOf`/`Set.copyOf` on a null element) or something a future change adds. Kept
            // because the cost of being wrong about "nothing here throws" is one store silently
            // keeping a released scope, and the cost of the try/catch is nothing.
            try {
                armStoreFence(handle.table(), tableRef, handle.params(), demanded);
            } catch (final RuntimeException e) {
                LOG.warn("could not tell table {} what is demanded; its fence is unchanged: {}",
                        tableRef, e.toString());
            }
        });
    }

    /**
     * Arm ONE source store's scope fence: tell {@code table} which of its own scopes are demanded.
     *
     * <p>Re-keyed from param ids to row COLUMNS with {@code ScopeMembership.byColumn}: a demand scope
     * names params and a row carries columns. The reasoning for sharing that helper, and what a
     * mis-keyed fence costs, is on the helper itself rather than repeated here.
     *
     * <p>A table with no params is STILL TOLD, with empty columns, rather than skipped — it keeps this
     * idempotent, so the caller does not have to reason about which tables have been told what.
     */
    private static void armStoreFence(final MaterializedTable table, final String tableId,
            final List<ScopeParam> params, final Set<TableScope> demanded) {
        if (params.isEmpty()) {
            table.scopeDemand(List.of(), Set.of());
            return;
        }
        final Map<String, String> columnById = new LinkedHashMap<>();
        final List<String> paramColumns = new ArrayList<>();
        for (final ScopeParam param : params) {
            columnById.put(param.id(), param.column());
            paramColumns.add(param.column());
        }
        final Set<FieldMap> forThisTable = new LinkedHashSet<>();
        for (final TableScope scope : demanded) {
            if (tableId.equals(scope.tableId())) {
                forThisTable.add(ScopeMembership.byColumn(scope.params(), columnById));
            }
        }
        table.scopeDemand(paramColumns, forThisTable);
    }

    /** Start a gap-recovering drain of one source table's bus stream into {@code target}. */
    private void startFeed(final String tableRef, final MaterializedTable target) {
        // Source health reaches the CLIENT from here (doc 08 `TABLE_STATUS`). The frame, its codec
        // entry, the client's decoder and the staleness UX all existed; the sender did not, so a
        // failing source looked exactly like a healthy one from a panel.
        final SourceTableFeed feed = new SourceTableFeed(transport, ADAPTER_GROUP, tableRef, target,
                this::onSourceStatus);
        feed.start();
        feeds.add(feed);
    }

    /**
     * Seeds the static demo tree (M6.21): two roots, a subtree under {@code a} two levels deep. Sorting
     * by {@code id} keeps siblings deterministic. The {@code parent} column references the row key space.
     * <pre>
     *   a (Alpha)            depth 0
     *   ├─ a-1 (Alpha-1)     depth 1, hasChildren
     *   │  └─ a-1-x          depth 2
     *   └─ a-2 (Alpha-2)     depth 1, leaf
     *   b (Bravo)            depth 0, leaf
     * </pre>
     */
    private static void seedTree(final MaterializedTable treeTable) {
        treeTable.apply(treeNode("a", "", "Alpha"));
        treeTable.apply(treeNode("b", "", "Bravo"));
        treeTable.apply(treeNode("a-1", "a", "Alpha-1"));
        treeTable.apply(treeNode("a-2", "a", "Alpha-2"));
        treeTable.apply(treeNode("a-1-x", "a-1", "Alpha-1-X"));
    }

    private static RecordDelta treeNode(final String id, final String parent, final String label) {
        return new RecordDelta.Upsert(RecordKey.of(id), FieldMap.builder()
                .string("id", id)
                .string(TREE_PARENT_COLUMN, parent)
                .string("label", label)
                .build());
    }

    /**
     * The monolith's command service (router + adapter bridge), or null before startup.
     *
     * @return the command service {@link #start()} created, or {@code null} before it has run
     */
    public CommandService commandService() {
        return commandService;
    }

    /** Compile the command catalog from the active (profile-selected) metadata, or empty if none yet. */
    private static CommandCatalog commandCatalog() {
        final MetadataService metadata = MetadataService.instance();
        if (metadata == null) {
            return CommandCatalog.EMPTY;
        }
        return metadata.active(metadata.activeAppId()).map(CommandCatalog::compile).orElse(CommandCatalog.EMPTY);
    }

    /**
     * The running backend, or null before startup and after shutdown (used by container-instantiated endpoints).
     *
     * @return the started backend, or {@code null} outside its lifetime
     */
    public static @Nullable MarketDataBackend instance() {
        return instance;
    }

    /**
     * Stop the data path: clear {@link #instance()}, then shut down the virtual tables, the command
     * service, demand, the plugin host with its sources, the table feeds and the transport.
     */
    @PreDestroy
    public void stop() {
        // No null guards: start() assigns every one of these unconditionally, and the container calls
        // this only for a bean whose @PostConstruct returned — it registers the destroy callback after
        // initialisation, so a start() that threw is never stopped.
        instance = null;
        virtualTableService.shutdown(); // detach the virtual tables' taps from the source tables
        commandService.close();
        demandCoordinator.close();
        demandPublisher.close();
        host.close();   // stops the source: the simulator and its subscription are torn down
        feeds.forEach(SourceTableFeed::close);
        transport.close();
    }

    /**
     * Test seam: report source health the way an ADAPTER does — onto the bus.
     *
     * <p>Deliberately the transport and not {@link #onSourceStatus}: this is the seam the whole
     * feature hangs on, and a seam that starts one step downstream of the wiring cannot see the
     * wiring break. Calling the listener directly would leave `startFeed` free to forget to pass one
     * — the exact defect this slice exists to fix — with every socket test still green. From here the
     * path under test is the real one: publisher → transport → the feed's record handler → its
     * generation fence → the listener → the sessions.
     */
    void publishStatusForTest(final String tableRef, final TableStatus status) {
        transport.recordPublisher(tableRef).status(status);
    }

    /**
     * The plugins in {@code webui.plugins.dir}, or an empty registry when the property is unset.
     *
     * <p>A failure of the plugin SET refuses at boot; a failure of one SOURCE degrades and is reported
     * ({@code MetadataSourceReconciler} warns and continues). The line is not arbitrary: discovery runs
     * once, before anything else, and a failure there means the operator's plugin set is not what they
     * believe it is, so nothing downstream can be trusted to mean what it says. One source failing later
     * is one among many, and the reconciler names it.
     *
     * <p>This is inherited policy, not a new one: {@code PluginLoadException}'s javadoc already rules a
     * bad plugin set "an operator error surfaced at boot, not at first use", the monolith already aborts
     * boot on a broken metadata definition, and the adapter already fails the process on a set-but-
     * missing plugin directory.
     */
    private static PluginRegistry discoverPlugins(final Environment env) {
        final String configured = env.getProperty("webui.plugins.dir", "");
        if (configured.isBlank()) {
            // Not merely "nothing to do": Path.of("") is the process WORKING DIRECTORY and
            // Files.isDirectory(Path.of("")) is true, so without this guard a blank property would make
            // the server scan its own working directory for *.jar and load whatever it found.
            return PluginRegistry.of(List.of());
        }
        final Path pluginDir = Path.of(configured);
        final PluginRegistry registry = PluginDiscovery.discover(pluginDir);
        LOG.info("loaded {} plugin(s) from webui.plugins.dir={}", registry.size(), pluginDir);
        return registry;
    }

    /** Preload {@code plugin} for the next backend start (see {@link #TEST_PLUGINS}). */
    static void registerPluginForTest(final DiscoveredPlugin plugin) {
        // Idempotent by plugin id: two test classes may want the same fixture source, and a registry
        // built with the same id twice is a startup failure rather than a duplicate.
        final String id = plugin.descriptor().pluginId();
        if (TEST_PLUGINS.stream().noneMatch(p -> p.descriptor().pluginId().equals(id))) {
            TEST_PLUGINS.add(plugin);
        }
    }

    /**
     * Record a source-health report and fan it out to clients — but only when the STATE moved.
     *
     * <p>A source reports its health on its own cadence, not on transitions: a poller that keeps
     * failing republishes {@code ERROR} every tick. One fan-out costs {@code sessions x subscriptions}
     * frames, so a flapping or merely chatty source would bill every client for a fact it already
     * holds. The state is the whole payload a client sees ({@code detail} does not travel), so a
     * report that does not change it changes nothing observable — it is stored, not sent.
     */
    private void onSourceStatus(final String tableRef, final TableStatus status) {
        // Store and decide in ONE atomic step. `put` followed by a comparison is two, and two reports
        // racing on one table can then interleave so that BOTH see the other's value as the previous
        // one and neither publishes — a transition lost rather than coalesced, with nothing to
        // correct it because the source has no further change to report.
        final AtomicBoolean changed = new AtomicBoolean();
        latestStatus.compute(tableRef, (table, previous) -> {
            changed.set(previous == null || previous.state() != status.state());
            return status;
        });
        if (!changed.get()) {
            return;
        }
        statusFanOuts.incrementAndGet();
        final SessionManager sessions = SessionManager.instance();
        if (sessions != null) {
            sessions.publishTableStatus(tableRef);
        }
    }

    /** How many status transitions have been fanned out to the sessions ({@code statusFanOuts}). */
    long statusFanOutsForTest() {
        return statusFanOuts.get();
    }

    /**
     * Re-read {@code scope} from its source now (ADR-0035 slice 4d); empty when nothing holds it.
     *
     * @param scope the table and scope params to re-read
     * @return the read's outcome when it completes; empty before {@link #start()}, for a push table, or
     *     for a scope nothing holds
     */
    public Optional<CompletionStage<RefreshOutcome>> refresh(final TableScope scope) {
        return host == null ? Optional.empty() : host.refresh(scope);
    }

    /**
     * True when {@code tableRef} is a table the framework re-materialises (slice 4d).
     *
     * @param tableRef the table id
     * @return {@code true} for a pull table; {@code false} for a push table, an unknown one, or before
     *     {@link #start()}
     */
    public boolean isPullTable(final String tableRef) {
        return host != null && host.isPullTable(tableRef);
    }

    /**
     * False when {@code scope} was read manually too recently — the per-SOURCE floor (slice 4d).
     *
     * <p>A {@code true} answer stamps the attempt, so it starts the floor for the next request.
     *
     * @param scope the table and scope params a manual refresh names
     * @return {@code true} if a manual read may start now; {@code false} if the floor has not elapsed,
     *     no source serves the table, or before {@link #start()}
     */
    public boolean allowManualRefresh(final TableScope scope) {
        return host != null && host.allowManualRefresh(scope);
    }

    /**
     * Why one of {@code scopes} cannot be served, or empty (ADR-0035 §6, slice 8).
     *
     * <p>The {@code host == null} guard is not defensive noise here, it is one of the slice's rulings:
     * before {@code start()} has run there is nothing to ask, and "no answer" must mean "serve it" —
     * the same answer as a source that is restarting, or one that lives in another process.
     *
     * @param scopes the physical scopes a subscription implies: one for a source table, several for a
     *     virtual one
     * @return the first refusal a source gave, or empty to serve the subscription
     */
    public Optional<DefaultPluginHost.ScopeRefusal> refuseScopes(final Collection<TableScope> scopes) {
        return host == null ? Optional.empty() : host.refuseScopes(scopes);
    }

    /**
     * What {@code scope} is currently showing (ADR-0035 §4), or empty when nothing materialises it.
     *
     * <p>Empty is the answer for every PUSH table, which is why a `SUB_STATE` frame is never sent for
     * one: a stream that is always live has no refresh to be in the middle of and no truncation to
     * report, and sending it {@code {false,false}} would invite a reader to render "not refreshing"
     * as a fact about a table that will never refresh.
     *
     * @param scope the table and scope params
     * @return the scope's refresh and truncation state, or empty for a push table, a scope nothing
     *     materialises, or before {@link #start()}
     */
    public Optional<ScopeState> scopeState(final TableScope scope) {
        return host == null ? Optional.empty() : host.scopeState(scope);
    }

    /**
     * The current source health for {@code tableRef}, or empty when nothing has been reported.
     *
     * <p>Read at SEND time rather than captured when a transition happened, so an out-of-order
     * delivery cannot leave a client holding a status the source has moved past.
     *
     * @param tableRef the table id
     * @return the latest status reported for the table, or empty if none has been
     */
    public Optional<TableStatus> tableStatus(final String tableRef) {
        return Optional.ofNullable(latestStatus.get(tableRef));
    }

    /** The single writer of this UI server's demand (ADR-0035); null before {@code start()}. */
    DemandCoordinator demandCoordinator() {
        return demandCoordinator;
    }

    /**
     * The subscribable table + schema for {@code tableRef}, or empty if no such table exists.
     *
     * @param tableRef the table id a SUBSCRIBE names
     * @return the table's handle, or empty if this backend serves no such table
     */
    public Optional<TableHandle> tableHandle(final String tableRef) {
        return Optional.ofNullable(tables.get(tableRef));
    }

    /**
     * A subscribable table and the column schema announced in its SUBSCRIBED frame.
     *
     * @param table   the materialized rows a subscription reads from
     * @param schema  the column schema announced in the SUBSCRIBED frame
     * @param params  the table's declared SCOPE params (ADR-0035), empty for an unparameterised table.
     *                Carried on the handle because the session validates an incoming value against the
     *                declaration, and the session has a handle rather than the metadata.
     * @param derived whether this is a VIRTUAL table's output rather than a source — which decides
     *                whether its store is scope-fenced ({@link #tellStores}). Carried on the handle,
     *                in the same put that makes the table reachable, for the same reason {@code params}
     *                is: the alternative was reading it from {@code VirtualTableService}'s contract,
     *                which is assigned AFTER the handle is published, so a demand publish landing in
     *                that window saw a virtual output absent from the contract, fenced it as a source,
     *                and — because later publishes then skip it — never cleared the fence. One write,
     *                one source of truth, no window. (Found by this MR's review.)
     */
    public record TableHandle(MaterializedTable table, List<ColumnSchema> schema,
            List<ScopeParam> params, boolean derived) {

        /**
         * The pre-ADR-0035 shape: a table that declares no scope params.
         *
         * @param materialized the materialized rows a subscription reads from
         * @param columns the column schema announced in the SUBSCRIBED frame
         */
        public TableHandle(final MaterializedTable materialized, final List<ColumnSchema> columns) {
            this(materialized, columns, List.of());
        }

        /**
         * A SOURCE table — the default, because every source site predates the flag.
         *
         * @param materialized the materialized rows a subscription reads from
         * @param columns the column schema announced in the SUBSCRIBED frame
         * @param scopeParams the table's declared scope params, empty for an unparameterised table
         */
        public TableHandle(final MaterializedTable materialized, final List<ColumnSchema> columns,
                final List<ScopeParam> scopeParams) {
            this(materialized, columns, scopeParams, false);
        }
    }
}
