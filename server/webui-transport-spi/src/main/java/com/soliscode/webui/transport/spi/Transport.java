package com.soliscode.webui.transport.spi;

import java.util.concurrent.CompletionStage;

/**
 * The Internal Bus between the adapter and UI-server tiers (ADR-0003, transport-spi.md). One
 * contract, two implementations (in-proc for the monolith/tests, Kafka for production) with
 * identical semantics. M1 covers record streams, snapshots, and demand; command request/reply
 * is added with the Command Router (M5).
 */
public interface Transport extends AutoCloseable {

    /** Adapter side: a publisher for one table's record stream. */
    RecordPublisher recordPublisher(String tableId);

    /** UI-server side: subscribe to a table's record stream (per-key ordered, gap-reported). */
    RecordSubscription subscribeRecords(String tableId, RecordHandler handler);

    /** Adapter side: register a snapshot provider for a table. */
    SnapshotServer snapshotServer(String tableId, SnapshotProvider provider);

    /** UI-server side: request a point-in-time snapshot with its high-water watermark. */
    CompletionStage<SnapshotResponse> requestSnapshot(String tableId, SnapshotRequest request);

    /** UI-server side: declare demanded tables (idempotent, full-set semantics). */
    DemandPublisher demandPublisher(String uiServerId);

    /** Adapter side: the union of demanded tables across all UI servers. */
    DemandView demandView();

    @Override
    void close();
}
