package com.soliscode.webui.transport.spi;

import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * The Internal Bus between the adapter and UI-server tiers (ADR-0003, transport-spi.md). One
 * contract, two implementations (in-proc for the monolith/tests, Kafka for production) with
 * identical semantics. M1 covers sequenced delta streams and demand signaling; snapshot
 * request/response (with adapterGroup routing + per-partition watermark) lands with the Kafka impl
 * and plugin host (M4); command request/reply with the Command Router (M5).
 */
public interface Transport extends AutoCloseable {

    /** Adapter side: a publisher for one table's delta stream. */
    RecordPublisher recordPublisher(String tableId);

    /**
     * UI-server side: subscribe to a table's delta stream starting strictly after the given
     * per-partition watermark — i.e. deliver only records with {@code seq >}
     * {@code fromWatermark.get(partition)} (absent partitions start at 0, delivering all). This is the
     * snapshot-then-deltas resume path: pass {@link SnapshotResponse#highWaterSeqByPartition()} so a
     * recovering consumer replays only post-snapshot deltas rather than the whole retained stream
     * (transport-spi.md §Snapshots; subscription-manager.md). Per-key ordering holds; gaps above the
     * watermark are reported via {@link RecordHandler#onGap}.
     */
    RecordSubscription subscribeRecords(
            String tableId, Map<Integer, Long> fromWatermark, RecordHandler handler);

    /**
     * UI-server side: subscribe from the start of the retained stream (watermark 0 on every partition)
     * — a stateless first read with no prior snapshot. Production resume uses the
     * {@link #subscribeRecords(String, Map, RecordHandler) watermark overload}.
     */
    default RecordSubscription subscribeRecords(final String tableId, final RecordHandler handler) {
        return subscribeRecords(tableId, Map.of(), handler);
    }

    /**
     * UI-server side: subscribe with a starting lease {@code fromEpoch} (issue #44 slice 2). The
     * subscription treats a record whose lease epoch is below this as a fenced-out zombie holder's
     * straggler, and one above it as a singleton failover (reported via {@link RecordHandler#onTakeover}).
     * The default ignores {@code fromEpoch} — only a multi-holder transport (Kafka) fences records; the
     * monolith/in-proc transport is seq-continuous across a clean handoff and needs no fence.
     */
    default RecordSubscription subscribeRecords(final String tableId,
            final Map<Integer, Long> fromWatermark, final long fromEpoch, final RecordHandler handler) {
        return subscribeRecords(tableId, fromWatermark, handler);
    }

    /**
     * Adapter side: register the provider that serves snapshot requests for a table. The transport
     * captures the per-partition high-water {@code seq} when serving and stamps it on the response, so
     * the provider supplies only rows (transport-spi.md §Snapshots).
     */
    SnapshotServer snapshotServer(String tableId, SnapshotProvider provider);

    /**
     * Adapter side: register a provider with the serving tenure's {@code leaseEpoch} (issue #44 slice 3) —
     * a cross-process requester serves only from a provider whose epoch is at least its expected epoch, so a
     * superseded singleton holder's snapshot is fenced out. {@code leaseEpoch == 0} means unfenced (a
     * non-singleton source). The default drops the epoch (delegates to {@link #snapshotServer(String,
     * SnapshotProvider)}); a multi-holder transport (Kafka) overrides it to route + fence by epoch.
     */
    default SnapshotServer snapshotServer(final String tableId, final long leaseEpoch,
            final SnapshotProvider provider) {
        return snapshotServer(tableId, provider);
    }

    /**
     * UI-server side: request a point-in-time snapshot of a table, routed to the owning
     * {@code adapterGroup} (the caller resolves the group from metadata). Completes exceptionally if no
     * provider is registered for the table in that group.
     */
    CompletionStage<SnapshotResponse> requestSnapshot(
            String adapterGroup, String tableId, SnapshotRequest request);

    /**
     * Adapter side: a publisher for the adapter→UI notification stream of {@code adapterGroup}
     * (notification-service.md; issue #52). The default throws — a transport gains notification support by
     * overriding it (both the in-proc and Kafka transports do). Notifications are low-volume ORDERED events
     * (not table state): no seq/gap/snapshot recovery, at-least-once toward each UI server, deduped by id.
     */
    default NotificationPublisher notificationPublisher(final String adapterGroup) {
        throw new UnsupportedOperationException("notification transport not supported by this transport");
    }

    /**
     * UI-server side: subscribe to the notifications an adapter group publishes, delivering each to
     * {@code handler}. {@code uiServerId} scopes the subscription to this UI instance so every instance
     * independently receives every notification published while it is subscribed (fan-out — Kafka: one
     * consumer group per UI instance; delivery is at-least-once toward a positioned subscriber, not a
     * replay of notifications published before it subscribed — those heal via {@code recent()} backfill).
     * The default throws (see {@link #notificationPublisher(String)}).
     */
    default NotificationSubscription subscribeNotifications(
            final String uiServerId, final String adapterGroup, final NotificationHandler handler) {
        throw new UnsupportedOperationException("notification transport not supported by this transport");
    }

    /** UI-server side: declare demanded tables (idempotent, full-set semantics). */
    DemandPublisher demandPublisher(String uiServerId);

    /** Adapter side: the union of demanded tables across all UI servers. */
    DemandView demandView();

    /**
     * UI-server side: the command transport used by the Command Router to send commands toward the
     * owning adapter group and receive replies (command-router.md). The default throws — a transport
     * gains command support by overriding it (the in-proc transport does; Kafka command transport is a
     * later milestone).
     */
    default CommandClient commandClient() {
        throw new UnsupportedOperationException("command transport not supported by this transport");
    }

    /**
     * Adapter side: register the handler that executes commands for {@code adapterGroup}. The default
     * throws (see {@link #commandClient()}).
     */
    default CommandServer commandServer(final String adapterGroup, final CommandHandler handler) {
        throw new UnsupportedOperationException("command transport not supported by this transport");
    }

    /**
     * Adapter side: whether the bus is currently reachable — a bounded liveness probe backing the
     * "bus connected" half of {@code /health/ready} (server-apps-and-plugins.md §webui-adapter-app).
     * The in-proc transport is always connected; the Kafka transport probes the broker. Implementations
     * must bound the check (it must never block readiness indefinitely) and return {@code false} rather
     * than throw on failure.
     */
    default boolean isConnected() {
        return true;
    }

    /**
     * Adapter side: the lease manager electing one active member per singleton source in an adapter group
     * (plugin-host.md §adapterGroup). The default grants every lease unconditionally — correct for the
     * monolith and single-adapter deployments; a multi-member transport (Kafka) overrides it.
     */
    default LeaseManager leaseManager() {
        return SingleMemberLeaseManager.INSTANCE;
    }

    @Override
    void close();
}
