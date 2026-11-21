/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The inbound throttle's observable behavior: immediate publish within the rate, last-value coalescing +
 * drain over the rate, drop-counting when {@code coalesce=false}, the {@code onClear} barrier, per-key
 * independence, the absolute per-source cap, and fencing on close.
 */
class ThrottlingListenerTest {

    private static final RecordKey K1 = RecordKey.of("k1");
    private static final RecordKey K2 = RecordKey.of("k2");

    private final MutableClock clock = new MutableClock(Instant.EPOCH);
    private final RecordingListener downstream = new RecordingListener();
    private final RecordingScheduler scheduler = new RecordingScheduler();

    @Test
    void publishesImmediatelyWithinPerKeyRate() {
        final ThrottlingListener throttle = start(ThrottleConfig.perKey(10, true));
        throttle.onRecord(K1, field(1));

        assertEquals(1, downstream.published.size());
        assertInstanceOf(RecordDelta.Upsert.class, downstream.published.get(0));
    }

    @Test
    void coalescesOverRateThenDrainsTheMergedValue() {
        final SourceThrottle source = new SourceThrottle(ThrottleConfig.perKey(10, true), clock);
        final ThrottlingListener throttle = source.newListener(downstream);
        throttle.start(scheduler);

        throttle.onRecord(K1, field("a", 1));     // immediate
        throttle.onPatch(K1, field("b", 2));      // within 100 ms ⇒ coalesced
        throttle.onPatch(K1, field("c", 3));      // coalesced onto the pending patch

        assertEquals(1, downstream.published.size(), "only the first publishes immediately");
        assertEquals(2, source.metrics().coalesced());

        clock.advanceMillis(100);                 // per-key interval elapsed
        scheduler.tick();                         // drain flushes the merged patch

        assertEquals(2, downstream.published.size());
        final RecordDelta drained = downstream.published.get(1);
        final RecordDelta.Patch patch = assertInstanceOf(RecordDelta.Patch.class, drained);
        assertTrue(patch.changed().has("b") && patch.changed().has("c"), "patches merged last-value");
    }

    @Test
    void dropsAndCountsWhenCoalesceDisabled() {
        final SourceThrottle source = new SourceThrottle(new ThrottleConfig(10, 0, false,
                ThrottleConfig.DEFAULT_DRAIN_INTERVAL), clock);
        final ThrottlingListener throttle = source.newListener(downstream);
        throttle.start(scheduler);

        throttle.onRecord(K1, field(1));          // immediate
        throttle.onRecord(K1, field(2));          // over rate ⇒ dropped

        assertEquals(1, downstream.published.size());
        assertEquals(1, source.metrics().dropped());
        assertEquals(0, source.metrics().coalesced());
        assertFalse(scheduler.hasPeriodicTask(), "no drain is scheduled when not coalescing");
    }

    @Test
    void onClearDropsPendingAndForwardsTheReset() {
        final ThrottlingListener throttle = start(ThrottleConfig.perKey(10, true));
        throttle.onRecord(K1, field(1));          // immediate
        throttle.onRecord(K1, field(2));          // coalesced into pending

        throttle.onClear();

        assertEquals(2, downstream.published.size());
        assertInstanceOf(RecordDelta.Clear.class, downstream.published.get(1));

        clock.advanceMillis(1_000);
        scheduler.tick();                         // pending was dropped by the barrier ⇒ nothing flushes
        assertEquals(2, downstream.published.size());
    }

    @Test
    void perKeyRatesAreIndependent() {
        final ThrottlingListener throttle = start(ThrottleConfig.perKey(10, true));
        throttle.onRecord(K1, field(1));
        throttle.onRecord(K2, field(1));          // a different key publishes immediately too

        assertEquals(2, downstream.published.size());
    }

    @Test
    void absoluteSourceCapGatesAcrossKeys() {
        final SourceThrottle source = new SourceThrottle(new ThrottleConfig(0, 1, true,
                ThrottleConfig.DEFAULT_DRAIN_INTERVAL), clock);    // 1 update/sec across all keys
        final ThrottlingListener throttle = source.newListener(downstream);
        throttle.start(scheduler);

        throttle.onRecord(K1, field(1));          // consumes the one token ⇒ publishes
        throttle.onRecord(K2, field(1));          // no token ⇒ coalesced

        assertEquals(1, downstream.published.size());
        assertEquals(1, source.metrics().coalesced());

        clock.advanceMillis(1_000);               // +1 token
        scheduler.tick();
        assertEquals(2, downstream.published.size());
    }

    @Test
    void absoluteCapServesAWaitingKeyFairlyBeforeAHotKeysReoffer() {
        final SourceThrottle source = new SourceThrottle(new ThrottleConfig(0, 1, true,
                ThrottleConfig.DEFAULT_DRAIN_INTERVAL), clock);    // 1 update/sec across all keys
        final ThrottlingListener throttle = source.newListener(downstream);
        throttle.start(scheduler);

        throttle.onRecord(K1, field(1));          // consumes the one token ⇒ publishes
        throttle.onRecord(K2, field(2));          // quiet key: no token ⇒ queued
        throttle.onRecord(K1, field(3));          // hot key re-offers: queues too (no jumping the line)
        assertEquals(1, downstream.published.size());

        clock.advanceMillis(1_000);               // +1 token
        scheduler.tick();
        assertEquals(2, downstream.published.size());
        final RecordDelta.Upsert served = assertInstanceOf(RecordDelta.Upsert.class, downstream.published.get(1));
        assertEquals(K2, served.key(), "the quiet key is served first (FIFO), not starved by the hot key");
    }

    @Test
    void coalescingDeleteThenPatchYieldsAReplacingUpsert() {
        final RecordDelta merged = ThrottlingListener.coalesce(
                new RecordDelta.Delete(K1), new RecordDelta.Patch(K1, field("x", 9)));
        final RecordDelta.Upsert upsert = assertInstanceOf(RecordDelta.Upsert.class, merged);
        assertTrue(upsert.fields().has("x"), "the patch starts a fresh row, not a merge onto stale columns");
    }

    @Test
    void closeFencesFurtherUpdatesAndCancelsDrain() {
        final ThrottlingListener throttle = start(ThrottleConfig.perKey(10, true));
        throttle.close();

        assertTrue(scheduler.cancelled());
        throttle.onRecord(K1, field(1));          // dropped: the instance has left service
        assertEquals(0, downstream.published.size());
    }

    private ThrottlingListener start(final ThrottleConfig config) {
        final ThrottlingListener throttle = new SourceThrottle(config, clock).newListener(downstream);
        throttle.start(scheduler);
        return throttle;
    }

    private static FieldMap field(final long value) {
        return field("n", value);
    }

    private static FieldMap field(final String column, final long value) {
        return FieldMap.builder().int64(column, value).build();
    }
}
