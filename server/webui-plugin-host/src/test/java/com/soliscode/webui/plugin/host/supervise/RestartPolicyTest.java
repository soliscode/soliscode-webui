/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestartPolicyTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void backoffIsExponentialAndCapped() {
        final RestartPolicy policy =
                RestartPolicy.withoutJitter(Duration.ofSeconds(1), Duration.ofSeconds(8), 100, Duration.ofMinutes(10));
        assertEquals(Duration.ofSeconds(1), policy.backoffFor(1));
        assertEquals(Duration.ofSeconds(2), policy.backoffFor(2));
        assertEquals(Duration.ofSeconds(4), policy.backoffFor(3));
        assertEquals(Duration.ofSeconds(8), policy.backoffFor(4));
        assertEquals(Duration.ofSeconds(8), policy.backoffFor(5), "capped at maxBackoff");
        assertEquals(Duration.ofSeconds(8), policy.backoffFor(40), "large attempt stays capped, no overflow");
    }

    @Test
    void jitterAddsUpToAFifthOnTopOfTheCappedBackoff() {
        final RestartPolicy noJitter =
                new RestartPolicy(Duration.ofSeconds(1), Duration.ofSeconds(60), 5, Duration.ofMinutes(10), () -> 0.0);
        final RestartPolicy fullJitter =
                new RestartPolicy(Duration.ofSeconds(1), Duration.ofSeconds(60), 5, Duration.ofMinutes(10), () -> 1.0);
        assertEquals(Duration.ofMillis(1000), noJitter.backoffFor(1));
        assertEquals(Duration.ofMillis(1200), fullJitter.backoffFor(1));
    }

    @Test
    void escalatesBackoffPerConsecutiveFailureUntilHealthyResetsIt() {
        final RestartPolicy policy =
                RestartPolicy.withoutJitter(Duration.ofSeconds(1), Duration.ofSeconds(60), 100, Duration.ofMinutes(10));
        assertEquals(Duration.ofSeconds(1), policy.onFailure(T0).backoff());
        assertEquals(Duration.ofSeconds(2), policy.onFailure(T0.plusSeconds(1)).backoff());
        assertEquals(Duration.ofSeconds(4), policy.onFailure(T0.plusSeconds(2)).backoff());
        policy.onHealthy();
        assertEquals(Duration.ofSeconds(1), policy.onFailure(T0.plusSeconds(3)).backoff(), "reset to base");
    }

    @Test
    void givesUpAfterBudgetRestartsWithinTheWindow() {
        final RestartPolicy policy =
                RestartPolicy.withoutJitter(Duration.ofSeconds(1), Duration.ofSeconds(60), 3, Duration.ofMinutes(10));
        assertTrue(policy.onFailure(T0).shouldRestart());
        assertTrue(policy.onFailure(T0.plusSeconds(1)).shouldRestart());
        assertTrue(policy.onFailure(T0.plusSeconds(2)).shouldRestart());
        assertFalse(policy.onFailure(T0.plusSeconds(3)).shouldRestart(), "4th in-window failure gives up");
    }

    @Test
    void slidingWindowAgesOutOldRestartsSoAStableSourceIsNotPenalised() {
        final RestartPolicy policy =
                RestartPolicy.withoutJitter(Duration.ofSeconds(1), Duration.ofSeconds(60), 2, Duration.ofMinutes(10));
        assertTrue(policy.onFailure(T0).shouldRestart());
        assertTrue(policy.onFailure(T0.plusSeconds(5)).shouldRestart());
        assertFalse(policy.onFailure(T0.plusSeconds(9)).shouldRestart(), "budget spent within the window");
        // Long after the window, the old restarts have aged out and the budget is available again.
        assertTrue(policy.onFailure(T0.plus(Duration.ofMinutes(20))).shouldRestart());
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> RestartPolicy.withoutJitter(
                Duration.ofSeconds(0), Duration.ofSeconds(60), 5, Duration.ofMinutes(10)));
        assertThrows(IllegalArgumentException.class, () -> RestartPolicy.withoutJitter(
                Duration.ofSeconds(10), Duration.ofSeconds(5), 5, Duration.ofMinutes(10)));
        assertThrows(IllegalArgumentException.class, () -> RestartPolicy.withoutJitter(
                Duration.ofSeconds(1), Duration.ofSeconds(60), 0, Duration.ofMinutes(10)));
        assertThrows(IllegalArgumentException.class, () -> RestartPolicy.withoutJitter(
                Duration.ofSeconds(1), Duration.ofSeconds(60), 5, Duration.ZERO));
    }
}
