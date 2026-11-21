/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.util.List;
import java.util.Map;
import java.util.Set;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Seeding resumes after a contained listener failure rather than skipping to patches. */
class MarketSimulatorSeedingTest {

    private static final int COUNT = 8;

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
    void everyInstrumentIsSeededDespiteAnEarlyListenerFailure() throws InterruptedException {
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        final PluginContext ctx = new SimplePluginContext("seed",
                Map.of("instrumentCount", Integer.toString(COUNT), "ticksPerSecond", "200"),
                scheduler);
        plugin.init(ctx);
        plugin.start();
        final SeedListener listener = new SeedListener(COUNT);
        final Subscription sub = plugin.subscribe(
                TableSpec.of("prices", List.of(MarketSimulatorPlugin.COL_SYMBOL)), listener);
        try {
            assertTrue(listener.await(5, TimeUnit.SECONDS),
                    "all instruments should be seeded; got " + listener.seeded.size());
            assertEquals(COUNT, listener.seeded.size());
        } finally {
            sub.close();
            plugin.stop();
        }
    }

    /** Throws on its first delivery, then records each distinctly seeded key. */
    private static final class SeedListener implements SubscriptionListener {

        private final Set<RecordKey> seeded = ConcurrentHashMap.newKeySet();
        private final CountDownLatch latch;
        private volatile boolean throwOnNext = true;

        private SeedListener(final int expected) {
            this.latch = new CountDownLatch(expected);
        }

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            if (throwOnNext) {
                throwOnNext = false;
                throw new IllegalStateException("induced first-delivery failure");
            }
            if (seeded.add(key)) {
                latch.countDown();
            }
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            // Not exercised before seeding completes.
        }

        @Override
        public void onDelete(final RecordKey key) {
            // Unused.
        }

        @Override
        public void onClear() {
            // Unused.
        }

        boolean await(final long timeout, final TimeUnit unit) throws InterruptedException {
            return latch.await(timeout, unit);
        }
    }
}
