package com.soliscode.webui.plugin.host.supervise;

import java.time.Duration;
import java.util.Objects;

/**
 * Supervisor timing knobs (plugin-host.md §Supervision): how often the host polls {@code health()} and
 * how long it waits for a {@code stop()} before abandoning a hung instance.
 *
 * @param healthPollInterval cadence of {@code health()} polling (default 10 s)
 * @param stopDeadline       how long {@code stop()} may take before the instance is abandoned (default
 *                           10 s); its classloader and scheduler are isolated, so leakage is bounded
 */
public record SupervisionConfig(Duration healthPollInterval, Duration stopDeadline) {

    public SupervisionConfig {
        requirePositive(healthPollInterval, "healthPollInterval");
        requirePositive(stopDeadline, "stopDeadline");
    }

    public static SupervisionConfig defaults() {
        return new SupervisionConfig(Duration.ofSeconds(10), Duration.ofSeconds(10));
    }

    private static void requirePositive(final Duration d, final String name) {
        Objects.requireNonNull(d, name);
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }
}
