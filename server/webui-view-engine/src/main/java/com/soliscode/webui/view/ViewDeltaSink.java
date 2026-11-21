/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

/**
 * Receiver of a view's {@link ViewDelta} stream — implemented by the Conflation Scheduler in
 * production (view-engine.md). One sink per subscription.
 *
 * <p><strong>Called holding the table's monitor.</strong> Every view operation — an applied record, a
 * viewport or filter change, a reseed — emits under {@code synchronized (table)}, so whatever lock an
 * implementation takes becomes reachable from that table's ingest and from every thread that holds it.
 * Everything an implementation can reach from here must END in a leaf lock (one under which nothing
 * else is called): the SWP seam's own monitor leads only to the conflation scheduler's per-subscription
 * state, which is a leaf. A session's send lock is not, and reaching it from here was a deadlock (#245,
 * session-manager.md §Lock order).
 */
@FunctionalInterface
public interface ViewDeltaSink {

    /**
     * Receives one delta of the view, called holding the table's monitor, as the interface states.
     *
     * @param delta the change to the subscription's view
     */
    void onViewDelta(ViewDelta delta);

    /**
     * Begin an atomic batch: between this and {@link #endBatch()} come the deltas of one view operation
     * (an applied record, a filter, sort or viewport change, a seed, a clear: #306) or of a whole
     * {@link MaterializedTable} reseed (#45). A batching sink buffers them and delivers the set atomically
     * (as one conflated batch), so a downstream flush never observes a window the view did not hold.
     * Calls are balanced and never nested: the view counts nesting and passes on only the outermost
     * pair. A record change below the viewport emits at most one delta, unbracketed. The default is a
     * no-op — a non-batching sink keeps delivering per delta.
     */
    default void beginBatch() {
        // non-batching sinks deliver each delta as it arrives
    }

    /** End the atomic batch — a batching sink hands over the buffered deltas as one batch here. */
    default void endBatch() {
        // paired with beginBatch(); no-op for a non-batching sink
    }
}
