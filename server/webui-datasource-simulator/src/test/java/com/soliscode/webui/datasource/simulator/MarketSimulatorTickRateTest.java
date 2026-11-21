/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code ticksPerSecond} is clamped to [1, 1000] (#303). Above 10^9 the walks' period
 * {@code 1_000_000_000 / ticksPerSecond} used to be zero, which a real scheduler refuses, so every prices
 * and ohlc-bars subscribe threw. The recording scheduler here refuses a non-positive period the same way.
 * Mutation: drop the upper clamp → the 2,000,000,000 case throws on subscribe (and 1001 gets a 999 µs period).
 */
class MarketSimulatorTickRateTest {

    @Test
    void theTickPeriodIsAtLeastOneMillisecondAndAtMostOneSecond() {
        final Map<String, Duration> expected = Map.of(
                "2000000000", Duration.ofMillis(1), "1000000001", Duration.ofMillis(1),
                "1001", Duration.ofMillis(1), "1000", Duration.ofMillis(1), "50", Duration.ofMillis(20),
                "1", Duration.ofSeconds(1), "0", Duration.ofSeconds(1), "-5", Duration.ofSeconds(1));
        for (final Map.Entry<String, Duration> rate : expected.entrySet()) {
            for (final String table : List.of("prices", MarketSimulatorPlugin.OHLC_TABLE)) {
                final Recording scheduler = new Recording();
                final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
                plugin.init(new SimplePluginContext("sim", Map.of("ticksPerSecond", rate.getKey(),
                        "instrumentCount", "5"), scheduler));
                plugin.start();
                plugin.subscribe(TableSpec.of(table, List.of(MarketSimulatorPlugin.COL_SYMBOL)), new Ignore());
                assertEquals(List.of(rate.getValue()), scheduler.periods,
                        table + " at ticksPerSecond " + rate.getKey());
                plugin.stop();
            }
        }
    }

    /** Records each repeating period and, as {@code ScheduledExecutorService} does, refuses a non-positive one. */
    private static final class Recording implements Scheduler {

        private final List<Duration> periods = new ArrayList<>();

        @Override
        public void execute(final Runnable task) {
            // not run
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            return handle();
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            if (period.isZero() || period.isNegative()) {
                throw new IllegalArgumentException("non-positive period " + period);
            }
            periods.add(period);
            return handle();
        }

        private static ScheduledHandle handle() {
            return new ScheduledHandle() {
                @Override
                public void cancel() {
                    // nothing scheduled
                }

                @Override
                public boolean isCancelled() {
                    return true;
                }
            };
        }
    }

    private static final class Ignore implements SubscriptionListener {
        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            // not asserted
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            // not asserted
        }

        @Override
        public void onDelete(final RecordKey key) {
            // not asserted
        }

        @Override
        public void onClear() {
            // not asserted
        }
    }
}
