package com.soliscode.webui.plugin.host;

import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.ingest.LastValueCache;
import com.soliscode.webui.plugin.host.ingest.SourceIngestBridge;
import com.soliscode.webui.plugin.host.supervise.InstanceListener;
import com.soliscode.webui.transport.spi.SnapshotServer;
import com.soliscode.webui.transport.spi.Transport;

/**
 * The host-side ingest wiring for one source: it owns, per table the source serves, a
 * {@link LastValueCache} fed by a {@link SourceIngestBridge} and a registered snapshot provider, and it
 * opens/closes the plugin's {@code subscribe} streams to match bus demand (plugin-host.md §Source
 * instantiation, §Snapshot service). Subscriptions open lazily — never at start — and only for demanded
 * tables this source actually serves.
 *
 * <p>The cache, bridge, and snapshot registration outlive the plugin instance: they are created once at
 * {@link #start()} and survive restarts, so snapshots keep serving from the last-value cache while a
 * crashed source is restarting. Subscriptions, by contrast, are bound to a single instance — this
 * runtime is the supervisor's {@link InstanceListener}, so on each restart it re-opens the demanded
 * subscriptions on the fresh instance ({@link #onActivate}) and drops the dead instance's handles
 * ({@link #onDeactivate}).
 *
 * <p>All subscription state — the demanded set, the active instance, and the open handles — is guarded
 * by {@code this}, so demand changes (from the UI-server tier, off any thread) and instance activations
 * (under the supervisor's monitor) reconcile against one consistent view. {@link #reconcile} is the one
 * place that touches the plugin's {@code subscribe}/{@code close}; both are plugin-SPI calls made off
 * the supervisor's transition path except during (de)activation, mirroring how {@code start()} already
 * runs under that monitor.
 */
public final class SourceRuntime implements InstanceListener, AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SourceRuntime.class.getName());

    private final String sourceId;
    private final boolean subscribeCapable;
    private final Map<String, Table> tables;

    /** Demanded tables this source serves (already intersected with {@link #tables}). */
    private final Set<String> demanded = new HashSet<>();
    /** Open subscriptions on the active instance, keyed by tableId. */
    private final Map<String, Subscription> open = new LinkedHashMap<>();
    private DataSourcePlugin active;
    private boolean started;
    private boolean closed;

    private SourceRuntime(final String source, final boolean canSubscribe, final Map<String, Table> served) {
        this.sourceId = source;
        this.subscribeCapable = canSubscribe;
        this.tables = served;
    }

    /**
     * Build the ingest wiring for {@code definition}'s tables over {@code transport}: a cache + bridge
     * per table, ready for {@link #start()} to register snapshot providers. No transport side effects
     * yet (registration is deferred to {@code start} so a source whose id is rejected as a duplicate
     * never clobbers the live source's snapshot provider for a shared table).
     */
    static SourceRuntime create(final Transport transport, final SourceDefinition definition,
            final boolean subscribeCapable) {
        Objects.requireNonNull(transport, "transport");
        final Map<String, Table> served = new LinkedHashMap<>();
        for (final TableSpec spec : definition.tables()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(spec.tableId(), cache, transport.recordPublisher(spec.tableId()));
            served.put(spec.tableId(), new Table(spec, cache, bridge, transport));
        }
        return new SourceRuntime(definition.sourceId(), subscribeCapable, served);
    }

    /** Register the snapshot provider for each served table. Called once, after the source id is claimed. */
    synchronized void start() {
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
     * close those no longer demanded. Tables this source does not serve are ignored.
     */
    public synchronized void demand(final Set<String> tableIds) {
        if (closed) {
            return;
        }
        demanded.clear();
        for (final String tableId : tableIds) {
            if (tables.containsKey(tableId)) {
                demanded.add(tableId);
            }
        }
        reconcile();
    }

    @Override
    public synchronized void onActivate(final DataSourcePlugin instance) {
        if (closed) {
            return;
        }
        // A fresh instance: any handles still mapped belong to the prior (now-stopped) instance, so drop
        // them without closing (onDeactivate already did, in the normal path) and re-open against the new
        // one to match current demand.
        open.clear();
        active = instance;
        reconcile();
    }

    @Override
    public synchronized void onDeactivate() {
        // The instance is being stopped; its subscriptions die with its stop(), so forget the handles
        // rather than closing them (closing would be a plugin-SPI call under the supervisor monitor).
        open.clear();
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
        // The supervisor's stop() fires onDeactivate (clearing open) before the host closes the runtime,
        // so open is normally already empty; close anything left defensively — the instance may still be
        // alive on the stopSource path, in which case these are real demand-drop closes.
        closeAll();
        active = null;
        for (final Table table : tables.values()) {
            table.deregisterSnapshotProvider();
        }
    }

    /** Bring {@link #open} in line with {@link #demanded} on the {@link #active} instance. Caller holds the lock. */
    private void reconcile() {
        // Close subscriptions no longer demanded (a real demand-drop on the live instance).
        open.entrySet().removeIf(entry -> {
            if (demanded.contains(entry.getKey())) {
                return false;
            }
            closeQuietly(entry.getKey(), entry.getValue());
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
            try {
                open.put(tableId, active.subscribe(table.spec, table.bridge));
            } catch (final RuntimeException e) {
                // A failed subscribe leaves the table un-opened; the source's health/supervision path
                // governs recovery (a restart re-activates and reconciles again). Don't abort the others.
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " failed to subscribe table " + tableId, e);
            }
        }
    }

    private void closeAll() {
        for (final Map.Entry<String, Subscription> entry : new ArrayList<>(open.entrySet())) {
            closeQuietly(entry.getKey(), entry.getValue());
        }
        open.clear();
    }

    private void closeQuietly(final String tableId, final Subscription subscription) {
        try {
            subscription.close();
        } catch (final RuntimeException e) {
            LOG.log(Level.WARNING,
                    () -> "source " + sourceId + " failed to close subscription for " + tableId, e);
        }
    }

    /** Per-table ingest fixtures: the spec, its last-value cache, the bridge feeding it, and the bus. */
    private static final class Table {

        private final TableSpec spec;
        private final LastValueCache cache;
        private final SourceIngestBridge bridge;
        private final Transport transport;
        private SnapshotServer snapshotServer;

        private Table(final TableSpec tableSpec, final LastValueCache lastValueCache,
                final SourceIngestBridge ingestBridge, final Transport bus) {
            this.spec = tableSpec;
            this.cache = lastValueCache;
            this.bridge = ingestBridge;
            this.transport = bus;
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
    }
}
