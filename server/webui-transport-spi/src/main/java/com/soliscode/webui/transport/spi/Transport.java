/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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

    /**
     * Adapter side: a publisher for one table's delta stream.
     *
     * @param tableId the table whose delta stream to publish, as named in the metadata
     * @return a thread-safe publisher for that table's stream; close it when the adapter stops publishing
     */
    RecordPublisher recordPublisher(String tableId);

    /**
     * UI-server side: subscribe to a table's delta stream starting strictly after the given
     * per-partition watermark — i.e. deliver only records with {@code seq >}
     * {@code fromWatermark.get(partition)} (absent partitions start at 0, delivering all). This is the
     * snapshot-then-deltas resume path: pass {@link SnapshotResponse#highWaterSeqByPartition()} so a
     * recovering consumer replays only post-snapshot deltas rather than the whole retained stream
     * (transport-spi.md §Snapshots; subscription-manager.md). Per-key ordering holds; gaps above the
     * watermark are reported via {@link RecordHandler#onGap}.
     *
     * @param tableId       the table whose delta stream to subscribe to, as named in the metadata
     * @param fromWatermark the per-partition {@code seq} to resume strictly after; a partition absent from
     *                      the map starts at 0
     * @param handler       the consumer the transport delivers deltas, clears, gaps and status to
     * @return the subscription handle; close it to stop delivery
     */
    RecordSubscription subscribeRecords(
            String tableId, Map<Integer, Long> fromWatermark, RecordHandler handler);

    /**
     * UI-server side: subscribe from the start of the retained stream (watermark 0 on every partition)
     * — a stateless first read with no prior snapshot. Production resume uses the
     * {@link #subscribeRecords(String, Map, RecordHandler) watermark overload}.
     *
     * @param tableId the table whose delta stream to subscribe to, as named in the metadata
     * @param handler the consumer the transport delivers deltas, clears, gaps and status to
     * @return the subscription handle; close it to stop delivery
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
     *
     * @param tableId       the table whose delta stream to subscribe to, as named in the metadata
     * @param fromWatermark the per-partition {@code seq} to resume strictly after; a partition absent from
     *                      the map starts at 0
     * @param fromEpoch     the lease epoch the subscriber expects the source's current holder to have
     * @param handler       the consumer the transport delivers deltas, clears, gaps, takeovers and status to
     * @return the subscription handle; close it to stop delivery
     */
    default RecordSubscription subscribeRecords(final String tableId,
            final Map<Integer, Long> fromWatermark, final long fromEpoch, final RecordHandler handler) {
        return subscribeRecords(tableId, fromWatermark, handler);
    }

    /**
     * Adapter side: register the provider that serves snapshot requests for a table. The transport
     * captures the per-partition high-water {@code seq} when serving and stamps it on the response, so
     * the provider supplies only rows (transport-spi.md §Snapshots).
     *
     * @param tableId  the table the provider serves snapshots of, as named in the metadata
     * @param provider the supplier of the table's current last-value rows
     * @return the registration handle; close it to deregister the provider
     */
    SnapshotServer snapshotServer(String tableId, SnapshotProvider provider);

    /**
     * Adapter side: register a provider with the serving tenure's {@code leaseEpoch} (issue #44 slice 3) —
     * a cross-process requester serves only from a provider whose epoch is at least its expected epoch, so a
     * superseded singleton holder's snapshot is fenced out. {@code leaseEpoch == 0} means unfenced (a
     * non-singleton source). The default drops the epoch (delegates to {@link #snapshotServer(String,
     * SnapshotProvider)}); a multi-holder transport (Kafka) overrides it to route + fence by epoch.
     *
     * @param tableId    the table the provider serves snapshots of, as named in the metadata
     * @param leaseEpoch the serving tenure's lease epoch, or {@code 0} for an unfenced source
     * @param provider   the supplier of the table's current last-value rows
     * @return the registration handle; close it to deregister the provider
     */
    default SnapshotServer snapshotServer(final String tableId, final long leaseEpoch,
            final SnapshotProvider provider) {
        return snapshotServer(tableId, provider);
    }

    /**
     * UI-server side: request a point-in-time snapshot of a table, routed to the owning
     * {@code adapterGroup} (the caller resolves the group from metadata). Completes exceptionally if no
     * provider is registered for the table in that group, or none whose lease epoch is at least
     * {@link SnapshotRequest#fromEpoch()}.
     *
     * @param adapterGroup the adapter group that owns the table's source
     * @param tableId      the table to snapshot, as named in the metadata
     * @param request      the snapshot request: the minimum expected lease epoch and the scope's params
     * @return a stage completing with the rows and the per-partition watermark they reflect
     */
    CompletionStage<SnapshotResponse> requestSnapshot(
            String adapterGroup, String tableId, SnapshotRequest request);

    /**
     * Adapter side: a publisher for the adapter→UI notification stream of {@code adapterGroup}
     * (notification-service.md; issue #52). The default throws — a transport gains notification support by
     * overriding it (both the in-proc and Kafka transports do). Notifications are low-volume ORDERED events
     * (not table state): no seq/gap/snapshot recovery, at-least-once toward each UI server, deduped by id.
     *
     * @param adapterGroup the adapter group whose notification stream to publish to
     * @return a thread-safe publisher for that group's notification stream
     * @throws UnsupportedOperationException by default, when the transport does not support notifications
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
     *
     * @param uiServerId   the subscribing UI server instance; each instance receives every notification
     * @param adapterGroup the adapter group whose notifications to receive
     * @param handler      the receiver; the in-process transport calls it synchronously on the publisher's
     *                     thread, Kafka on the subscription's consumer thread
     * @return the subscription handle; close it to stop delivery
     * @throws UnsupportedOperationException by default, when the transport does not support notifications
     */
    default NotificationSubscription subscribeNotifications(
            final String uiServerId, final String adapterGroup, final NotificationHandler handler) {
        throw new UnsupportedOperationException("notification transport not supported by this transport");
    }

    /**
     * UI-server side: declare demanded tables (idempotent, full-set semantics).
     *
     * @param uiServerId the UI server instance whose demand the publisher declares; each instance's set
     *                   replaces only its own previous set
     * @return the publisher for that instance's demand; close it when the instance stops demanding
     */
    DemandPublisher demandPublisher(String uiServerId);

    /**
     * Adapter side: the union of demanded tables across all UI servers.
     *
     * @return the live view of the demand union
     */
    DemandView demandView();

    /**
     * UI-server side: the command transport used by the Command Router to send commands toward the
     * owning adapter group and receive replies (command-router.md). The default throws — a transport
     * gains command support by overriding it (the in-proc transport does; Kafka command transport is a
     * later milestone).
     *
     * @return the UI-server-side command transport
     * @throws UnsupportedOperationException by default, when the transport does not support commands
     */
    default CommandClient commandClient() {
        throw new UnsupportedOperationException("command transport not supported by this transport");
    }

    /**
     * Adapter side: register the handler that executes commands for {@code adapterGroup}. The default
     * throws (see {@link #commandClient()}).
     *
     * @param adapterGroup the adapter group whose commands the handler executes
     * @param handler      the handler that executes each routed command and emits its reply
     * @return the registration handle; close it to stop serving commands for that group
     * @throws UnsupportedOperationException by default, when the transport does not support commands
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
     *
     * @return {@code true} if the bus is reachable; {@code false} if the probe failed or timed out
     */
    default boolean isConnected() {
        return true;
    }

    /**
     * Adapter side: the lease manager electing one active member per singleton source in an adapter group
     * (plugin-host.md §adapterGroup). The default grants every lease unconditionally — correct for the
     * monolith and single-adapter deployments; a multi-member transport (Kafka) overrides it.
     *
     * @return the lease manager that elects the active member of each singleton source
     */
    default LeaseManager leaseManager() {
        return SingleMemberLeaseManager.INSTANCE;
    }

    @Override
    void close();
}
