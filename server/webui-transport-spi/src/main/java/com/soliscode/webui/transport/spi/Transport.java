package com.soliscode.webui.transport.spi;

/**
 * The Internal Bus between the adapter and UI-server tiers (ADR-0003, transport-spi.md). One
 * contract, two implementations (in-proc for the monolith/tests, Kafka for production) with
 * identical semantics. M1 covers sequenced delta streams and demand signaling; snapshot
 * request/response (with adapterGroup routing + watermark) lands with the Kafka impl and plugin
 * host (M4), and command request/reply with the Command Router (M5).
 */
public interface Transport extends AutoCloseable {

    /** Adapter side: a publisher for one table's delta stream. */
    RecordPublisher recordPublisher(String tableId);

    /** UI-server side: subscribe to a table's delta stream (per-key ordered, gap-reported). */
    RecordSubscription subscribeRecords(String tableId, RecordHandler handler);

    /** UI-server side: declare demanded tables (idempotent, full-set semantics). */
    DemandPublisher demandPublisher(String uiServerId);

    /** Adapter side: the union of demanded tables across all UI servers. */
    DemandView demandView();

    @Override
    void close();
}
