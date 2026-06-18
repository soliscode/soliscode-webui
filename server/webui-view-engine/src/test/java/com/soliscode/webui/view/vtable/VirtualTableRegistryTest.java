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

/** Reference-counted sharing of virtual tables: built once, shared, torn down on the last release. */
class VirtualTableRegistryTest {

    private static final VirtualTableSpec SPEC = new VirtualTableSpec("vt", "src",
            List.of(new StageSpec.Filter("qty != 0")));
    private static final Map<String, Map<String, FieldType>> SCHEMAS =
            Map.of("src", Map.of("qty", FieldType.INT64));

    @Test
    void sharesOneInstanceAndTearsDownOnLastRelease() {
        final FakeSource source = new FakeSource();
        final AtomicInteger built = new AtomicInteger();
        final Supplier<VirtualTable> creator = () -> {
            built.incrementAndGet();
            return VirtualTable.instantiate(SPEC, SCHEMAS, source, delta -> { });
        };
        final VirtualTableRegistry registry = new VirtualTableRegistry();

        final VirtualTableRegistry.Lease first = registry.acquire("vt", creator);
        final VirtualTableRegistry.Lease second = registry.acquire("vt", creator);
        assertEquals(1, built.get(), "the second acquire shares the first instance");
        assertEquals(1, source.openSubscriptions(), "subscribed once (its single source table)");
        assertTrue(registry.isLive("vt"));

        first.close();
        assertTrue(registry.isLive("vt"), "still live while one lease remains");
        assertEquals(1, source.openSubscriptions());

        second.close();
        assertFalse(registry.isLive("vt"), "torn down when the last lease is released");
        assertEquals(0, source.openSubscriptions(), "the shared instance's subscriptions are closed");

        second.close();   // idempotent
        assertFalse(registry.isLive("vt"));
    }
}
