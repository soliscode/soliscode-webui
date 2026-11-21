/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Throttle-config factories, the {@code enabled()} predicate, and constructor validation. */
class ThrottleConfigTest {

    @Test
    void unlimitedIsDisabled() {
        assertFalse(ThrottleConfig.unlimited().enabled());
    }

    @Test
    void perKeyIsEnabledAndCarriesTheCoalesceChoice() {
        final ThrottleConfig config = ThrottleConfig.perKey(10, false);
        assertTrue(config.enabled());
        assertEquals(10, config.maxUpdatesPerSecPerKey());
        assertEquals(0, config.maxUpdatesPerSec());
        assertFalse(config.coalesce());
        assertEquals(ThrottleConfig.DEFAULT_DRAIN_INTERVAL, config.drainInterval());
    }

    @Test
    void anAbsoluteCapAloneAlsoEnables() {
        assertTrue(new ThrottleConfig(0, 500_000, true, ThrottleConfig.DEFAULT_DRAIN_INTERVAL).enabled());
    }

    @Test
    void rejectsNegativeRatesAndNonPositiveDrain() {
        final Duration drain = ThrottleConfig.DEFAULT_DRAIN_INTERVAL;
        assertThrows(IllegalArgumentException.class, () -> new ThrottleConfig(-1, 0, true, drain));
        assertThrows(IllegalArgumentException.class, () -> new ThrottleConfig(0, -1, true, drain));
        assertThrows(IllegalArgumentException.class, () -> new ThrottleConfig(1, 0, true, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new ThrottleConfig(1, 0, true, Duration.ofMillis(-5)));
    }
}
