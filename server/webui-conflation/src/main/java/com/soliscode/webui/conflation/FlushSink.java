package com.soliscode.webui.conflation;

import java.util.List;

import com.soliscode.webui.view.ViewDelta;

/**
 * Receives a subscription's conflated, merged {@link ViewDelta} batch at each flush — one logical
 * {@code DELTA} frame per subscription (conflation-scheduler.md). In production the implementation
 * encodes the batch and enqueues it on the connection's {@link Lane#DATA} (M1.7 protocol/gateway).
 */
@FunctionalInterface
public interface FlushSink {

    void onFlush(int subId, List<ViewDelta> deltas);
}
