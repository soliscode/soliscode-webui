/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reference-counted sharing of virtual tables: built once, shared, lingered on the last release. */
class VirtualTableRegistryTest {

    private static final VirtualTableSpec SPEC = new VirtualTableSpec("vt", "src",
            List.of(new StageSpec.Filter("qty != 0")));
    private static final Map<String, Map<String, FieldType>> SCHEMAS =
            Map.of("src", Map.of("qty", FieldType.INT64));

    /**
     * A hand-driven linger scheduler that faithfully models the real one: it records every scheduled
     * teardown and its cancel state, and can run a specific teardown REGARDLESS of cancel — modelling a task
     * that had already started when a cancel landed (which {@code ScheduledFuture.cancel(false)} can't stop).
     */
    private static final class ManualLinger implements LingerScheduler {
        private final List<Runnable> scheduled = new ArrayList<>();
        private final List<Boolean> cancelled = new ArrayList<>();

        @Override
        public Handle scheduleTeardown(final Runnable teardown) {
            final int index = scheduled.size();
            scheduled.add(teardown);
            cancelled.add(false);
            return () -> cancelled.set(index, true);
        }

        int count() {
            return scheduled.size();
        }

        boolean cancelled(final int index) {
            return cancelled.get(index);
        }

        /** Run the i-th scheduled teardown regardless of its cancel state (models a task already running). */
        void run(final int index) {
            scheduled.get(index).run();
        }

        /** Fire the latest window's teardown iff it was not cancelled (models a normal expiry). */
        void fireLatestIfLive() {
            final int index = scheduled.size() - 1;
            if (index >= 0 && !cancelled.get(index)) {
                scheduled.get(index).run();
            }
        }
    }

    private final AtomicInteger built = new AtomicInteger();

    private Supplier<VirtualTable> creator(final FakeSource source) {
        return () -> {
            built.incrementAndGet();
            return VirtualTable.instantiate(SPEC, SCHEMAS, source, delta -> { });
        };
    }

    @Test
    void sharesOneInstanceAndLingersUntilExpiryOnLastRelease() {
        final FakeSource source = new FakeSource();
        final ManualLinger linger = new ManualLinger();
        final VirtualTableRegistry registry = new VirtualTableRegistry(linger);

        final VirtualTableRegistry.Lease first = registry.acquire("vt", creator(source));
        final VirtualTableRegistry.Lease second = registry.acquire("vt", creator(source));
        assertEquals(1, built.get(), "the second acquire shares the first instance");
        assertEquals(1, source.openSubscriptions(), "subscribed once (its single source table)");
        assertTrue(registry.isLive("vt"));

        first.close();
        assertTrue(registry.isLive("vt"), "still live while one lease remains");
        assertEquals(0, linger.count(), "no linger scheduled while a lease is held");

        second.close();
        // The last release LINGERS — not torn down yet.
        assertTrue(registry.isLive("vt"), "lingering after the last release, not torn down");
        assertEquals(1, source.openSubscriptions(), "still subscribed during the linger window");
        assertEquals(1, linger.count(), "a teardown is scheduled");

        linger.fireLatestIfLive();
        assertFalse(registry.isLive("vt"), "torn down when the linger window elapses");
        assertEquals(0, source.openSubscriptions(), "the shared instance's subscriptions are closed");

        second.close();   // idempotent
        assertFalse(registry.isLive("vt"));
    }

    @Test
    void reAcquireDuringLingerCancelsTeardownAndReusesTheInstance() {
        final FakeSource source = new FakeSource();
        final ManualLinger linger = new ManualLinger();
        final VirtualTableRegistry registry = new VirtualTableRegistry(linger);

        registry.acquire("vt", creator(source)).close(); // last release → lingering
        assertEquals(1, linger.count());

        final VirtualTableRegistry.Lease reacquired = registry.acquire("vt", creator(source));
        assertEquals(1, built.get(), "re-acquired the lingering instance, not a rebuild");
        assertEquals(1, source.openSubscriptions(), "the same subscription is reused");
        assertTrue(linger.cancelled(0), "the pending teardown was cancelled");

        linger.fireLatestIfLive(); // the cancelled teardown does not fire
        assertTrue(registry.isLive("vt"), "still live after re-acquire");

        reacquired.close();
        assertEquals(2, linger.count(), "a fresh linger is scheduled on the new last release");
        linger.fireLatestIfLive();
        assertFalse(registry.isLive("vt"));
    }

    @Test
    void aStaleTeardownDoesNotCollapseALaterLingerWindow() {
        // The race: teardown A starts running (blocked on the lock), a re-acquire cancels A but can't stop
        // it, then a fresh release opens window B. A must NOT tear the table down inside B's window.
        final FakeSource source = new FakeSource();
        final ManualLinger linger = new ManualLinger();
        final VirtualTableRegistry registry = new VirtualTableRegistry(linger);

        registry.acquire("vt", creator(source)).close();      // schedules teardown A (index 0)
        final VirtualTableRegistry.Lease reacquired = registry.acquire("vt", creator(source)); // cancels A
        reacquired.close();                                   // schedules a FRESH teardown B (index 1)

        linger.run(0); // A runs late despite being cancelled — its generation is stale, so it is a no-op
        assertTrue(registry.isLive("vt"), "a stale teardown must not collapse the newer linger window");

        linger.run(1); // B is the current window — it tears down
        assertFalse(registry.isLive("vt"));
    }

    @Test
    void theDefaultRegistryLingersAndReusesOnReAcquire() {
        // The no-arg registry uses the real 30s daemon scheduler; assert it lingers (no immediate teardown)
        // and that a re-acquire cancels the pending future and reuses the instance.
        final FakeSource source = new FakeSource();
        final VirtualTableRegistry registry = new VirtualTableRegistry();

        registry.acquire("vt", creator(source)).close();
        assertTrue(registry.isLive("vt"), "the last release lingers (30s), not an immediate teardown");
        final VirtualTableRegistry.Lease reacquired = registry.acquire("vt", creator(source));
        assertEquals(1, built.get(), "reused the lingering instance");
        reacquired.close();
    }
}
