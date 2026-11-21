/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code ohlc-bars} table (issue #55) aggregates each symbol's ticks into a current OHLC bar and rolls
 * the bar over on a {@code barIntervalMs} bucket boundary — a real candlestick source. Bar timestamps are
 * wall-clock, so the test drives ticks (virtual scheduler) and asserts the aggregation INVARIANTS + that a
 * rollover occurs, not exact bars/counts.
 */
class MarketSimulatorOhlcTest {

    private static final int COUNT = 4;

    private VirtualThreadScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new VirtualThreadScheduler();
    }

    @AfterEach
    void tearDown() {
        scheduler.close();
    }

    @Test
    void ohlcBarsAggregateTicksAndRollOverWithConsistentInvariants() throws InterruptedException {
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        // Short bars (50ms) so the wall-clock rollover happens quickly under the driven ticks.
        final PluginContext ctx = new SimplePluginContext("ohlc",
                Map.of("instrumentCount", Integer.toString(COUNT), "ticksPerSecond", "200",
                        "updatesPerTick", Integer.toString(COUNT), "barIntervalMs", "50"),
                scheduler);
        plugin.init(ctx);
        plugin.start();

        final OhlcCapture listener = new OhlcCapture();
        final Subscription sub = plugin.subscribe(
                TableSpec.of(MarketSimulatorPlugin.OHLC_TABLE,
                        List.of(MarketSimulatorPlugin.COL_SYMBOL)),
                listener);
        try {
            assertTrue(listener.rollover.await(10, TimeUnit.SECONDS),
                    "no OHLC bar rollover observed");
            synchronized (listener) {
                assertEquals(COUNT, listener.bars.size(), "every symbol should seed a bar");
                for (final Bar bar : listener.bars.values()) {
                    assertNotNull(bar.open);
                    // High is the running max, low the running min, close the latest — all within [low, high].
                    assertTrue(bar.high.compareTo(bar.open) >= 0, "high < open");
                    assertTrue(bar.high.compareTo(bar.close) >= 0, "high < close");
                    assertTrue(bar.high.compareTo(bar.low) >= 0, "high < low");
                    assertTrue(bar.low.compareTo(bar.open) <= 0, "low > open");
                    assertTrue(bar.low.compareTo(bar.close) <= 0, "low > close");
                    assertTrue(bar.volume >= 0, "negative volume");
                }
            }
        } finally {
            sub.close();
            plugin.stop();
        }
    }

    /** The current merged bar for one symbol (partial patches merged into the seeded full row). */
    private static final class Bar {
        private BigDecimal open;
        private BigDecimal high;
        private BigDecimal low;
        private BigDecimal close;
        private long volume;
    }

    /**
     * Merges per-symbol OHLC rows: {@code onRecord} seeds a full bar; a rollover {@code onPatch} carries
     * {@code barStart} + all four OHLC (a reset); a within-bar {@code onPatch} carries high/low/close/volume.
     * Signals {@link #rollover} the first time a symbol's {@code barStart} advances.
     */
    private static final class OhlcCapture implements SubscriptionListener {

        private final Map<RecordKey, Bar> bars = new HashMap<>();
        private final CountDownLatch rollover = new CountDownLatch(1);

        @Override
        public synchronized void onRecord(final RecordKey key, final FieldMap fields) {
            final Bar bar = new Bar();
            bar.open = fields.getDecimal(MarketSimulatorPlugin.COL_OHLC_OPEN);
            bar.high = fields.getDecimal(MarketSimulatorPlugin.COL_OHLC_HIGH);
            bar.low = fields.getDecimal(MarketSimulatorPlugin.COL_OHLC_LOW);
            bar.close = fields.getDecimal(MarketSimulatorPlugin.COL_OHLC_CLOSE);
            bar.volume = fields.getLong(MarketSimulatorPlugin.COL_OHLC_VOLUME);
            bars.put(key, bar);
        }

        @Override
        public synchronized void onPatch(final RecordKey key, final FieldMap changed) {
            final Bar bar = bars.get(key);
            if (bar == null) {
                return;
            }
            if (changed.getLong(MarketSimulatorPlugin.COL_OHLC_BAR_START) != null) {
                // Rollover: a new bar (barStart + all four OHLC reset); open changes only here.
                bar.open = changed.getDecimal(MarketSimulatorPlugin.COL_OHLC_OPEN);
                rollover.countDown();
            }
            bar.high = changed.getDecimal(MarketSimulatorPlugin.COL_OHLC_HIGH);
            bar.low = changed.getDecimal(MarketSimulatorPlugin.COL_OHLC_LOW);
            bar.close = changed.getDecimal(MarketSimulatorPlugin.COL_OHLC_CLOSE);
            bar.volume = changed.getLong(MarketSimulatorPlugin.COL_OHLC_VOLUME);
        }

        @Override
        public void onDelete(final RecordKey key) {
            // Unused — bars never delete.
        }

        @Override
        public void onClear() {
            // Unused.
        }
    }
}
