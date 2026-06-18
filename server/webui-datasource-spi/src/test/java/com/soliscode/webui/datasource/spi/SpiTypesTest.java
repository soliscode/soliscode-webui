package com.soliscode.webui.datasource.spi;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.support.MapConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpiTypesTest {

    @Test
    void descriptorRejectsBlankIdAndEmptyCapabilities() {
        assertThrows(IllegalArgumentException.class, () -> new PluginDescriptor(
                " ", Version.of(0, 1, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE)));
        assertThrows(IllegalArgumentException.class, () -> new PluginDescriptor(
                "p", Version.of(0, 1, 0), Version.of(0, 1, 0), Set.of()));
    }

    @Test
    void descriptorSupportsReflectsCapabilities() {
        final PluginDescriptor d = new PluginDescriptor("p", Version.of(0, 1, 0),
                Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));
        assertTrue(d.supports(Capability.SUBSCRIBE));
        assertFalse(d.supports(Capability.COMMAND));
    }

    @Test
    void tableSpecRequiresKeyColumns() {
        assertThrows(IllegalArgumentException.class, () -> TableSpec.of("t", List.of()));
        assertEquals(List.of("k"), TableSpec.of("t", List.of("k")).keyColumns());
    }

    @Test
    void healthFactories() {
        assertEquals(HealthStatus.State.UP, HealthStatus.up().state());
        assertEquals(HealthStatus.State.DEGRADED, HealthStatus.degraded("x").state());
        assertEquals(HealthStatus.State.DOWN, HealthStatus.down("x").state());
    }

    @Test
    void mapConfigTypedAccessAndFallback() {
        final MapConfig c = new MapConfig(Map.of("i", "7", "d", "1.5", "b", "true", "bad", "xx"));
        assertEquals(7, c.getInt("i", 0));
        assertEquals(1.5, c.getDouble("d", 0), 0.0);
        assertTrue(c.getBool("b", false));
        assertEquals(42, c.getInt("bad", 42), "unparseable falls back to default");
        assertEquals("def", c.getString("missing", "def"));
        assertTrue(c.getString("missing").isEmpty());
        assertEquals(9L, c.getLong("missing", 9L));
    }

    @Test
    void unsupportedCapabilityThrowsByDefault() {
        final DataSourcePlugin minimal = new DataSourcePlugin() {
            @Override
            public PluginDescriptor descriptor() {
                return new PluginDescriptor("p", Version.of(0, 1, 0),
                        Version.of(0, 1, 0), Set.of(Capability.QUERY));
            }

            @Override
            public void init(final PluginContext ctx) {
            }

            @Override
            public void start() {
            }

            @Override
            public void stop() {
            }

            @Override
            public HealthStatus health() {
                return HealthStatus.up();
            }
        };
        assertThrows(UnsupportedOperationException.class,
                () -> minimal.subscribe(TableSpec.of("t", List.of("k")), null));
        assertThrows(UnsupportedOperationException.class,
                () -> minimal.snapshot(TableSpec.of("t", List.of("k")), SnapshotRequest.of(10)));
        assertThrows(UnsupportedOperationException.class,
                () -> minimal.query(new QuerySpec("q", FieldMap.empty(), 50)));
        assertThrows(UnsupportedOperationException.class,
                () -> minimal.execute(new CommandRequest("c", UUID.randomUUID(),
                        FieldMap.empty(), Map.of(), Duration.ofSeconds(1)), null));
    }
}
