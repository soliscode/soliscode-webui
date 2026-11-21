/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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

/** The simulator's seeded universe is deterministic in {@code seed} (view-engine load reproducibility). */
class MarketSimulatorDeterminismTest {

    private static final int COUNT = 16;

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
    void sameSeedYieldsIdenticalInitialUniverse() throws InterruptedException {
        final Map<RecordKey, FieldMap> first = seedRows(7L);
        final Map<RecordKey, FieldMap> second = seedRows(7L);

        assertEquals(COUNT, first.size());
        assertEquals(first.keySet(), second.keySet());
        for (final RecordKey key : first.keySet()) {
            final BigDecimal p1 = first.get(key).getDecimal(MarketSimulatorPlugin.COL_PRICE);
            final BigDecimal p2 = second.get(key).getDecimal(MarketSimulatorPlugin.COL_PRICE);
            assertEquals(0, p1.compareTo(p2), "seed price differs at " + key);
            assertEquals(first.get(key).getLong(MarketSimulatorPlugin.COL_BID_SIZE),
                    second.get(key).getLong(MarketSimulatorPlugin.COL_BID_SIZE), "seed bid size differs at " + key);
            assertEquals(first.get(key).getLong(MarketSimulatorPlugin.COL_ASK_SIZE),
                    second.get(key).getLong(MarketSimulatorPlugin.COL_ASK_SIZE), "seed ask size differs at " + key);
        }
        final FieldMap sample = first.get(RecordKey.of("SIM00000"));
        assertNotNull(sample, "expected stable symbol formatting SIM00000");
        assertTrue(sample.getLong(MarketSimulatorPlugin.COL_BID_SIZE) > 0);
    }

    private Map<RecordKey, FieldMap> seedRows(final long seed) throws InterruptedException {
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        final PluginContext ctx = new SimplePluginContext("det",
                Map.of("instrumentCount", Integer.toString(COUNT), "ticksPerSecond", "100",
                        "seed", Long.toString(seed)),
                scheduler);
        plugin.init(ctx);
        plugin.start();
        final CapturingListener listener = new CapturingListener(COUNT);
        final Subscription sub = plugin.subscribe(
                TableSpec.of("prices", List.of(MarketSimulatorPlugin.COL_SYMBOL)), listener);
        try {
            assertTrue(listener.seeded.await(5, TimeUnit.SECONDS), "universe seed timed out");
            return Map.copyOf(listener.rows);
        } finally {
            sub.close();
            plugin.stop();
        }
    }

    /**
     * Keeps only the seeded rows ({@code onRecord}), signalling once all of them are delivered. Patches are
     * ignored: ticks start one period after the seed, so merging them would mix a timing-dependent number of
     * ticks into the universe being compared (#333).
     */
    private static final class CapturingListener implements SubscriptionListener {

        private final Map<RecordKey, FieldMap> rows = new ConcurrentHashMap<>();
        private final CountDownLatch seeded;

        private CapturingListener(final int expected) {
            this.seeded = new CountDownLatch(expected);
        }

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            rows.put(key, fields);
            seeded.countDown();
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            // Ticks are not part of the seeded universe.
        }

        @Override
        public void onDelete(final RecordKey key) {
            // The prices table never deletes.
        }

        @Override
        public void onClear() {
            // The prices table never clears.
        }
    }
}
