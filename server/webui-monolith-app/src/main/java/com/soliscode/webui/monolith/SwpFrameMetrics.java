/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.HashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.protocol.generated.v1.MsgType;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Per-lane outbound-frame counters ({@code swp.frames.out{lane}}, doc 10 / SLO D1). One Counter is
 * pre-registered per writer lane at construction; {@link #recordOut} maps a frame type to its lane
 * ({@link Metrics#frameLane}) and increments — a cheap {@code HashMap.get} + increment on the per-frame
 * send hot path, with no Counter lookup-or-create per call. Shared by every {@link ResumableSession}.
 */
@Component
final class SwpFrameMetrics {

    private final Map<String, Counter> byLane = new HashMap<>();

    SwpFrameMetrics(final MeterRegistry registry) {
        for (final String lane :
                new String[] {
                    Metrics.LANE_COMMAND, Metrics.LANE_CONTROL, Metrics.LANE_SNAPSHOT, Metrics.LANE_DATA
                }) {
            byLane.put(lane, Counter.builder(Metrics.SWP_FRAMES_OUT).tag(Metrics.TAG_LANE, lane).register(registry));
        }
    }

    /** Count one frame written to a client, on the lane its type rides. */
    void recordOut(final MsgType type) {
        final Counter counter = byLane.get(Metrics.frameLane(type));
        if (counter != null) {
            counter.increment();
        }
    }
}
