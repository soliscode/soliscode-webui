package com.soliscode.webui.view.vtable;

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

    /** A hand-driven linger scheduler: the test fires or observes teardown instead of waiting on a clock. */
    private static final class ManualLinger implements LingerScheduler {
        private Runnable pending;

        @Override
        public Handle scheduleTeardown(final Runnable teardown) {
            this.pending = teardown; // only one table lingers at a time in these tests
            return () -> {
                pending = null;
            };
        }

        boolean hasPending() {
            return pending != null;
        }

        void fireExpiry() {
            final Runnable task = pending;
            pending = null;
            if (task != null) {
                task.run();
            }
        }
    }

    @Test
    void sharesOneInstanceAndLingersUntilExpiryOnLastRelease() {
        final FakeSource source = new FakeSource();
        final AtomicInteger built = new AtomicInteger();
        final Supplier<VirtualTable> creator = () -> {
            built.incrementAndGet();
            return VirtualTable.instantiate(SPEC, SCHEMAS, source, delta -> { });
        };
        final ManualLinger linger = new ManualLinger();
        final VirtualTableRegistry registry = new VirtualTableRegistry(linger);

        final VirtualTableRegistry.Lease first = registry.acquire("vt", creator);
        final VirtualTableRegistry.Lease second = registry.acquire("vt", creator);
        assertEquals(1, built.get(), "the second acquire shares the first instance");
        assertEquals(1, source.openSubscriptions(), "subscribed once (its single source table)");
        assertTrue(registry.isLive("vt"));

        first.close();
        assertTrue(registry.isLive("vt"), "still live while one lease remains");
        assertFalse(linger.hasPending(), "no linger scheduled while a lease is held");

        second.close();
        // The last release LINGERS — not torn down yet.
        assertTrue(registry.isLive("vt"), "lingering after the last release, not torn down");
        assertEquals(1, source.openSubscriptions(), "still subscribed during the linger window");
        assertTrue(linger.hasPending(), "a teardown is scheduled");

        linger.fireExpiry();
        assertFalse(registry.isLive("vt"), "torn down when the linger window elapses");
        assertEquals(0, source.openSubscriptions(), "the shared instance's subscriptions are closed");

        second.close();   // idempotent
        assertFalse(registry.isLive("vt"));
    }

    @Test
    void reAcquireDuringLingerCancelsTeardownAndReusesTheInstance() {
        final FakeSource source = new FakeSource();
        final AtomicInteger built = new AtomicInteger();
        final Supplier<VirtualTable> creator = () -> {
            built.incrementAndGet();
            return VirtualTable.instantiate(SPEC, SCHEMAS, source, delta -> { });
        };
        final ManualLinger linger = new ManualLinger();
        final VirtualTableRegistry registry = new VirtualTableRegistry(linger);

        registry.acquire("vt", creator).close(); // last release → lingering
        assertTrue(linger.hasPending());

        final VirtualTableRegistry.Lease reacquired = registry.acquire("vt", creator);
        assertEquals(1, built.get(), "re-acquired the lingering instance, not a rebuild");
        assertEquals(1, source.openSubscriptions(), "the same subscription is reused");
        assertFalse(linger.hasPending(), "the pending teardown was cancelled");

        // A stale expiry that somehow still fires must not tear down a re-held table.
        linger.fireExpiry();
        assertTrue(registry.isLive("vt"), "still live after re-acquire");

        reacquired.close();
        assertTrue(linger.hasPending(), "a fresh linger is scheduled on the new last release");
        linger.fireExpiry();
        assertFalse(registry.isLive("vt"));
    }

    @Test
    void theDefaultRegistryLingersAndReusesOnReAcquire() {
        // The no-arg registry uses the real 30s daemon scheduler; assert it lingers (no immediate teardown)
        // and that a re-acquire cancels the pending future and reuses the instance.
        final AtomicInteger built = new AtomicInteger();
        final Supplier<VirtualTable> creator = () -> {
            built.incrementAndGet();
            return VirtualTable.instantiate(SPEC, SCHEMAS, new FakeSource(), delta -> { });
        };
        final VirtualTableRegistry registry = new VirtualTableRegistry();

        registry.acquire("vt", creator).close();
        assertTrue(registry.isLive("vt"), "the last release lingers (30s), not an immediate teardown");
        final VirtualTableRegistry.Lease reacquired = registry.acquire("vt", creator);
        assertEquals(1, built.get(), "reused the lingering instance");
        reacquired.close();
    }
}
