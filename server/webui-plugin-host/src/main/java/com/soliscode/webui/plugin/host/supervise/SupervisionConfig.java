/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import java.time.Duration;
import java.util.Objects;

/**
 * Supervisor timing knobs (plugin-host.md §Supervision). For now just the {@code health()} poll cadence;
 * the previous instance is stopped fire-and-forget (a hung stop is abandoned, not waited on), so a stop
 * deadline is not enforced here — graceful drain-with-deadline at host shutdown lands with the host
 * lifecycle slice.
 *
 * @param healthPollInterval cadence of {@code health()} polling (default 10 s)
 */
public record SupervisionConfig(Duration healthPollInterval) {

    /**
     * Validates the cadence.
     *
     * @throws IllegalArgumentException when {@code healthPollInterval} is zero or negative
     */
    public SupervisionConfig {
        Objects.requireNonNull(healthPollInterval, "healthPollInterval");
        if (healthPollInterval.isNegative() || healthPollInterval.isZero()) {
            throw new IllegalArgumentException("healthPollInterval must be positive");
        }
    }

    /**
     * The production setting.
     *
     * @return a config polling {@code health()} every 10 s
     */
    public static SupervisionConfig defaults() {
        return new SupervisionConfig(Duration.ofSeconds(10));
    }
}
