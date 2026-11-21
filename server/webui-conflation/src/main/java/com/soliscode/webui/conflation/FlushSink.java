/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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

    /**
     * Delivers one flush of a subscription. Called by {@link ConflationScheduler} holding its flush lock,
     * never with a subscription's state lock held. If this throws a {@link RuntimeException}, the batch's
     * keys are put back in the dirty set and resent, at their latest values, by the next flush.
     *
     * @param subId the client's subscription id the batch belongs to
     * @param deltas the net, non-empty delta batch since the previous successful flush
     */
    void onFlush(int subId, List<ViewDelta> deltas);
}
