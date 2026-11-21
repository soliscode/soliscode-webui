/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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

    /** Counters at zero. */
    public ThrottleMetrics() {
        // both counters start at zero
    }

    void recordCoalesced() {
        coalesced.incrementAndGet();
    }

    void recordDropped() {
        dropped.incrementAndGet();
    }

    /**
     * Total over-rate updates merged into a pending entry instead of published immediately.
     *
     * @return the running total since this throttle was created
     */
    public long coalesced() {
        return coalesced.get();
    }

    /**
     * Total over-rate updates discarded (a {@code coalesce=false} source).
     *
     * @return the running total since this throttle was created
     */
    public long dropped() {
        return dropped.get();
    }
}
