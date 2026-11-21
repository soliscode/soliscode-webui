/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Monolith {@code /actuator/health/readiness} contributor (doc 10 §Health and readiness): ready when
 * the SWP endpoint can serve and the instance is NOT draining. Readiness gates LB membership and
 * rolling-upgrade orchestration (doc 11) — a drain (graceful shutdown) flips this DOWN ahead of the
 * actual stop so new sessions route elsewhere while existing ones finish.
 *
 * <p>Mirrors {@link com.soliscode.webui.adapter AdapterReadinessHealthIndicator} on the adapter; the
 * bean name {@code monolithReadiness} is the one the readiness group includes (application.yaml).
 * Backend/metadata readiness is intentionally minimal here — the all-in-one monolith is serving once
 * Spring is up; the operationally meaningful gate is the drain flag (richer source/metadata readiness
 * can enrich this as those subsystems gain explicit ready signals).
 */
@Component
final class MonolithReadinessHealthIndicator implements HealthIndicator {

    private final DrainState drainState;

    MonolithReadinessHealthIndicator(final DrainState drain) {
        this.drainState = drain;
    }

    @Override
    public Health health() {
        if (drainState.draining()) {
            return Health.down().withDetail("reason", "draining").build();
        }
        return Health.up().withDetail("draining", false).build();
    }
}
