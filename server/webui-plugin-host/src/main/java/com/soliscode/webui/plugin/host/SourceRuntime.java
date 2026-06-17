package com.soliscode.webui.plugin.host;

import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.ingest.LastValueCache;
import com.soliscode.webui.plugin.host.ingest.SourceIngestBridge;
import com.soliscode.webui.plugin.host.supervise.InstanceListener;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SnapshotServer;
import com.soliscode.webui.transport.spi.Transport;

/**
 * The host-side ingest wiring for one source: it owns, per table the source serves, a
 * {@link LastValueCache} fed by a {@link SourceIngestBridge} and a registered snapshot provider, and it
 * opens/closes the plugin's {@code subscribe} streams to match bus demand (plugin-host.md §Source
 * instantiation, §Snapshot service). Subscriptions open lazily — never at start — and only for demanded
 * tables this source actually serves.
 *
 * <p>The cache, publisher, and snapshot registration outlive the plugin instance: they are created once
 * (publisher at {@link #create}, provider at {@link #start()}) and survive restarts, so snapshots keep
 * serving from the last-value cache while a crashed source is restarting. A subscription, by contrast,
 * is bound to a single instance via a per-activation {@link SourceIngestBridge}. This runtime is the
 * supervisor's {@link InstanceListener}: on each restart it re-opens the demanded subscriptions on the
 * fresh instance ({@link #onActivate}) and {@link SourceIngestBridge#detach() fences} the dead
 * instance's bridges ({@link #onDeactivate}) so an abandoned/hung instance that keeps ticking cannot
 * publish stale records over its replacement.
 *
 * <p>All subscription state — the demanded set, the active instance, and the open streams — is guarded
 * by {@code this}, so demand changes (from the UI-server tier, off any thread) and instance activations
 * (under the supervisor's monitor) reconcile against one consistent view. {@link #reconcile} is the one
 * place that touches the plugin's {@code subscribe}/{@code close}; those plugin-SPI calls are contained
 * ({@code Throwable}) so a faulty plugin can never wedge demand handling or the supervisor's transition.
 */
public final class SourceRuntime implements InstanceListener, DemandTarget, AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SourceRuntime.class.getName());

    private final String sourceId;
    private final boolean subscribeCapable;
    private final Map<String, Table> tables;

    /** Demanded tables this source serves (already intersected with {@link #tables}). */
    private final Set<String> demanded = new HashSet<>();
    /** Open streams on the active instance, keyed by tableId. */
    private final Map<String, OpenStream> open = new LinkedHashMap<>();
    private DataSourcePlugin active;
    private boolean started;
    private boolean closed;

    private SourceRuntime(final String source, final boolean canSubscribe, final Map<String, Table> served) {
        this.sourceId = source;
        this.subscribeCapable = canSubscribe;
        this.tables = served;
    }

    /**
     * Build the ingest wiring for {@code definition}'s tables over {@code transport}: a cache + record
     * publisher per table, ready for {@link #start()} to register snapshot providers. Snapshot
     * registration is deferred to {@code start} (so a source whose id is rejected as a duplicate never
     * clobbers the live source's provider for a shared table); a partial failure here closes any
     * publishers already created.
     */
    static SourceRuntime create(final Transport transport, final SourceDefinition definition,
            final boolean subscribeCapable) {
        Objects.requireNonNull(transport, "transport");
        final Map<String, Table> served = new LinkedHashMap<>();
        try {
            for (final TableSpec spec : definition.tables()) {
                served.put(spec.tableId(),
                        new Table(spec, new LastValueCache(), transport.recordPublisher(spec.tableId()), transport));
            }
        } catch (final RuntimeException e) {
            for (final Table table : served.values()) {
                table.closePublisher();
            }
            throw e;
        }
        return new SourceRuntime(definition.sourceId(), subscribeCapable, served);
    }

    /** Register the snapshot provider for each served table. Called once, after the source id is claimed. */
    synchronized void start() {
        if (closed) {
            throw new IllegalStateException("source runtime already closed: " + sourceId);
        }
        if (started) {
            throw new IllegalStateException("source runtime already started: " + sourceId);
        }
        started = true;
        for (final Table table : tables.values()) {
            table.registerSnapshotProvider();
        }
    }

    /**
     * Declare the set of demanded tables (full-set, idempotent — matching the bus demand contract) and
     * reconcile subscriptions: open streams for newly-demanded served tables on the active instance,
     * close those no longer demanded. Tables this source does not serve are ignored. The explicit seam
     * behind {@link SourceHandle#demand}; the bus-driven path is {@link #reconcileDemand}.
     */
    public synchronized void demand(final Set<String> tableIds) {
        if (closed) {
            return;
        }
        applyDemanded(tableIds);
        reconcile();
    }

    /**
     * Reconcile to current bus demand, read from {@code currentDemand} <em>inside this lock</em>. Reading
     * under the lock (rather than a value captured by the caller) is what makes concurrent reconciles
     * converge: when several router tasks and a new-source catch-up race, whichever acquires the lock
     * last reads the freshest demand, so the source never settles on a stale union regardless of how the
     * scheduler ordered the tasks (plugin-host.md §Source instantiation; demand is full-set/idempotent).
     */
    @Override
    public synchronized void reconcileDemand(final Supplier<Set<String>> currentDemand) {
        if (closed) {
            return;
        }
        applyDemanded(currentDemand.get());
        reconcile();
    }

    /** Replace the demanded set with the served subset of {@code tableIds}. Caller holds the lock. */
    private void applyDemanded(final Set<String> tableIds) {
        demanded.clear();
        for (final String tableId : tableIds) {
            if (tables.containsKey(tableId)) {
                demanded.add(tableId);
            }
        }
    }

    @Override
    public synchronized void onActivate(final DataSourcePlugin instance) {
        if (closed) {
            return;
        }
        // A fresh instance: any stream still mapped belongs to the prior (now-stopped) instance, so fence
        // and drop it (onDeactivate already did in the normal path) and re-open against the new one.
        fenceAndDrop();
        active = instance;
        reconcile();
    }

    @Override
    public synchronized void onDeactivate() {
        // The instance is being stopped; fence its bridges so a hung instance that keeps ticking is
        // dropped, and forget the handles (its stop() closes the streams — closing here would be a
        // plugin-SPI call under the supervisor monitor). Fencing is the correctness guard, not the close.
        fenceAndDrop();
        active = null;
    }

    /** Close open subscriptions and deregister snapshot providers. Idempotent. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        demanded.clear();
        // onDeactivate (via the supervisor's stop()) normally fenced and dropped the streams already, so
        // open is empty here; close anything left defensively — on the stopSource path the instance may
        // still be alive, in which case these are real demand-drop closes.
        for (final OpenStream stream : new ArrayList<>(open.values())) {
            stream.fenceAndClose();
        }
        open.clear();
        active = null;
        for (final Table table : tables.values()) {
            table.deregisterSnapshotProvider();
            table.closePublisher();
        }
    }

    /** Bring {@link #open} in line with {@link #demanded} on the {@link #active} instance. Caller holds the lock. */
    private void reconcile() {
        // Close subscriptions no longer demanded (a real demand-drop on the live instance) — fence first
        // so a slow close can't let a straggler publish after the drop.
        open.entrySet().removeIf(entry -> {
            if (demanded.contains(entry.getKey())) {
                return false;
            }
            entry.getValue().fenceAndClose();
            return true;
        });
        if (active == null || !subscribeCapable) {
            return;
        }
        // Open subscriptions for demanded-but-not-yet-open served tables on the active instance.
        for (final String tableId : demanded) {
            if (open.containsKey(tableId)) {
                continue;
            }
            final Table table = tables.get(tableId);
            final SourceIngestBridge bridge = table.newBridge();
            try {
                final Subscription subscription = active.subscribe(table.spec, bridge);
                if (subscription == null) {
                    // A misbehaving plugin: treat as a failed open rather than storing a null we'd later
                    // NPE on. Fence the bridge in case the plugin captured it before returning null, so an
                    // orphaned listener can't publish; the table stays unopened until the next reconcile.
                    bridge.detach();
                    LOG.log(Level.WARNING,
                            () -> "source " + sourceId + " subscribe returned null for table " + tableId);
                    continue;
                }
                open.put(tableId, new OpenStream(bridge, subscription));
            } catch (final Throwable t) {
                // Contain the plugin SPI call (Error included, per the SPI containment pattern). Fence the
                // bridge first: subscribe may have captured it as the listener before throwing, and it was
                // never stored in `open`, so this is the only chance to stop an orphan from publishing. The
                // table stays unopened and is re-tried on the next reconcile (a demand change or, more
                // usually, the supervisor restart that follows the unhealthy instance); other tables open.
                bridge.detach();
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " failed to subscribe table " + tableId, t);
            }
        }
    }

    /** Fence and forget every open stream without closing it (the bound instance's stop() does that). */
    private void fenceAndDrop() {
        for (final OpenStream stream : open.values()) {
            stream.bridge.detach();
        }
        open.clear();
    }

    /** An open subscription and the per-activation bridge feeding it, so the bridge can be fenced. */
    private final class OpenStream {

        private final SourceIngestBridge bridge;
        private final Subscription subscription;

        private OpenStream(final SourceIngestBridge ingestBridge, final Subscription sub) {
            this.bridge = ingestBridge;
            this.subscription = sub;
        }

        void fenceAndClose() {
            bridge.detach();
            try {
                subscription.close();
            } catch (final Throwable t) {
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " failed to close subscription for " + bridge.tableId(), t);
            }
        }
    }

    /** Per-table ingest fixtures: the spec, its last-value cache, the shared bus publisher, and providers. */
    private static final class Table {

        private final TableSpec spec;
        private final LastValueCache cache;
        private final RecordPublisher publisher;
        private final Transport transport;
        // Shared by every per-activation bridge of this table so cache writes are serialized table-wide
        // and a fenced bridge can never write concurrently with the fresh instance's bridge.
        private final Object writeLock = new Object();
        private SnapshotServer snapshotServer;

        private Table(final TableSpec tableSpec, final LastValueCache lastValueCache,
                final RecordPublisher recordPublisher, final Transport bus) {
            this.spec = tableSpec;
            this.cache = lastValueCache;
            this.publisher = recordPublisher;
            this.transport = bus;
        }

        SourceIngestBridge newBridge() {
            return new SourceIngestBridge(spec.tableId(), cache, publisher, writeLock);
        }

        void registerSnapshotProvider() {
            snapshotServer = transport.snapshotServer(spec.tableId(), request -> cache.rows(spec.tableId()));
        }

        void deregisterSnapshotProvider() {
            if (snapshotServer != null) {
                snapshotServer.close();
                snapshotServer = null;
            }
        }

        void closePublisher() {
            try {
                publisher.close();
            } catch (final Throwable t) {
                LOG.log(Level.WARNING, () -> "failed to close record publisher for table " + spec.tableId(), t);
            }
        }
    }
}
