package com.soliscode.webui.view;

/**
 * Receiver of a view's {@link ViewDelta} stream — implemented by the Conflation Scheduler in
 * production (view-engine.md). One sink per subscription.
 */
@FunctionalInterface
public interface ViewDeltaSink {

    void onViewDelta(ViewDelta delta);

    /**
     * Begin an atomic reseed batch (#45): between this and {@link #endBatch()} the deltas of a
     * whole {@link MaterializedTable} reseed are emitted, and a batching sink should buffer them and
     * deliver the set atomically (as one conflated batch) so a downstream flush can't observe a partial
     * reseed. The default is a no-op — a non-batching sink keeps delivering per delta.
     */
    default void beginBatch() {
        // non-batching sinks deliver each delta as it arrives
    }

    /** End the atomic reseed batch — a batching sink flushes the buffered deltas as one batch here. */
    default void endBatch() {
        // paired with beginBatch(); no-op for a non-batching sink
    }
}
