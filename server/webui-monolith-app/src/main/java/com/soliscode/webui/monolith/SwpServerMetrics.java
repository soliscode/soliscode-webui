/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.springframework.stereotype.Component;

import com.soliscode.webui.observability.Metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * UI-server gauges (doc 10 §UI server): active sessions (C1), active subscriptions and total windowed
 * rows across them (C3). Read-only — each gauge samples the live {@link SessionManager} registry on
 * scrape, so there is no hot-path cost and no state to maintain here. (Outbound-frame rates are the
 * separate {@link SwpFrameMetrics} counters; deeper UI-server metrics — conflation cadence, command
 * ack latency, view-engine apply latency — land with their owning modules in later M6.24 slices.)
 */
@Component
final class SwpServerMetrics {

    SwpServerMetrics(final MeterRegistry registry, final SessionManager sessions) {
        Gauge.builder(Metrics.SWP_SESSIONS_ACTIVE, sessions, SessionManager::activeSessionCount)
                .register(registry);
        Gauge.builder(Metrics.SWP_SUBSCRIPTIONS_ACTIVE, sessions, SessionManager::activeSubscriptionCount)
                .register(registry);
        Gauge.builder(Metrics.SWP_SUBSCRIPTIONS_ROWS, sessions, SessionManager::windowedRowCount)
                .register(registry);
    }
}
