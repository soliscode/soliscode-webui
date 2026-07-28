package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.webui.conflation.ConflationScheduler;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;

/**
 * One subscription's {@link ViewDeltaSink} — the seam between a view and the {@link ConflationScheduler}.
 *
 * <p>Buffers the view's seed deltas until {@link #activate}, which feeds the whole seed to conflation
 * atomically and then forwards subsequent deltas live — guarding the window between view creation and
 * conflation registration so nothing is lost and the seed is never split.
 *
 * <p>During an atomic virtual-table reseed (#45) the owning table brackets the view's whole reseed diff with
 * {@link #beginBatch}/{@link #endBatch}; this sink re-buffers those deltas and hands them to the scheduler as
 * ONE {@link ConflationScheduler#acceptAll} — conflated by key, atomic against a concurrent flush — so a
 * client never observes a partial reseed frame. Reseed deltas are isolated in their own buffer regardless of
 * activation state: if a reseed straddles activation, {@link #activate} still flushes the seed while the
 * reseed lands separately at {@link #endBatch}, so neither can be split by a flush.
 */
final class SubSink implements ViewDeltaSink {

    private final ConflationScheduler scheduler;
    private final int subId;
    private final List<ViewDelta> buffer = new ArrayList<>();      // pre-activation view seed
    private final List<ViewDelta> reseedBatch = new ArrayList<>(); // an in-flight reseed's deltas
    private ViewDeltaSink liveSink;
    private boolean live;
    private boolean batching;

    SubSink(final ConflationScheduler conflationScheduler, final int subscriptionId) {
        this.scheduler = conflationScheduler;
        this.subId = subscriptionId;
    }

    @Override
    public synchronized void onViewDelta(final ViewDelta delta) {
        if (batching) {
            reseedBatch.add(delta); // isolate a reseed's deltas (regardless of activation) — see endBatch()
        } else if (live) {
            liveSink.onViewDelta(delta);
        } else {
            buffer.add(delta); // pre-activation view seed
        }
    }

    @Override
    public synchronized void beginBatch() {
        batching = true;
    }

    @Override
    public synchronized void endBatch() {
        if (live) {
            // Hand the whole reseed diff to the scheduler atomically (conflated to the net visible frame).
            scheduler.acceptAll(subId, reseedBatch);
        } else {
            // Not activated yet: fold the reseed into the seed buffer so activate() flushes both as one batch.
            buffer.addAll(reseedBatch);
        }
        reseedBatch.clear();
        batching = false;
    }

    synchronized void activate(final ViewDeltaSink sink) {
        scheduler.acceptAll(subId, buffer);
        buffer.clear();
        this.liveSink = sink;
        this.live = true;
    }
}
