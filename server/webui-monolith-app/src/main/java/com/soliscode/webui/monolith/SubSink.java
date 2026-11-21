/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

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
 * <p>Every multi-delta view operation (#306), and a virtual-table reseed as a whole (#45), is bracketed with
 * {@link #beginBatch}/{@link #endBatch}; this sink re-buffers those deltas and hands them to the scheduler as
 * ONE {@link ConflationScheduler#acceptAll} — conflated by key, atomic against a concurrent flush — so a
 * client never observes a window the view did not hold. Batched deltas are isolated in their own buffer
 * regardless of activation state: if a batch straddles activation, {@link #activate} still flushes the seed
 * while the batch lands separately at {@link #endBatch}, so neither can be split by a flush.
 */
final class SubSink implements ViewDeltaSink {

    private final ConflationScheduler scheduler;
    private final int subId;
    private final List<ViewDelta> buffer = new ArrayList<>();      // pre-activation view seed
    private final List<ViewDelta> batch = new ArrayList<>();       // an open bracket's deltas
    /** The activated sink: null until {@link #activate}, which is what "live" means here. */
    private @Nullable ViewDeltaSink liveSink;
    private boolean batching;

    SubSink(final ConflationScheduler conflationScheduler, final int subscriptionId) {
        this.scheduler = conflationScheduler;
        this.subId = subscriptionId;
    }

    @Override
    public synchronized void onViewDelta(final ViewDelta delta) {
        if (batching) {
            batch.add(delta); // isolate a bracket's deltas (regardless of activation) — see endBatch()
        } else if (liveSink != null) {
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
        if (batch.isEmpty()) {
            batching = false; // an operation that changed nothing visible
            return;
        }
        if (liveSink != null) {
            // Hand the whole bracket to the scheduler atomically (conflated to the net visible frame).
            scheduler.acceptAll(subId, batch);
        } else {
            // Not activated yet: fold the batch into the seed buffer so activate() flushes both as one batch.
            buffer.addAll(batch);
        }
        batch.clear();
        batching = false;
    }

    synchronized void activate(final ViewDeltaSink sink) {
        scheduler.acceptAll(subId, buffer);
        buffer.clear();
        this.liveSink = sink;
    }
}
