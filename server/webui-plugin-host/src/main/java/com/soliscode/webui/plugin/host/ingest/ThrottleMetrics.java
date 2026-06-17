package com.soliscode.webui.plugin.host.ingest;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-source inbound-throttle counters (plugin-host.md §Performance notes): the running totals behind
 * {@code adapter.throttle.coalesced{source}} and {@code adapter.throttle.dropped{source}}. Shared by
 * all of a source's table listeners; a Micrometer binding reads these once observability lands.
 */
public final class ThrottleMetrics {

    private final AtomicLong coalesced = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();

    void recordCoalesced() {
        coalesced.incrementAndGet();
    }

    void recordDropped() {
        dropped.incrementAndGet();
    }

    /** Total over-rate updates merged into a pending entry instead of published immediately. */
    public long coalesced() {
        return coalesced.get();
    }

    /** Total over-rate updates discarded (a {@code coalesce=false} source). */
    public long dropped() {
        return dropped.get();
    }
}
