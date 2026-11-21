/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.support.MapConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    // ---- Versions are PER INTERFACE (ADR-0029 §8, #148 slice 7) ---------------------------------

    @Test
    void descriptorRequiresAtLeastOneSpiVersion() {
        // A descriptor claiming neither SPI describes nothing — and would load, since each version is
        // checked only when its interface is implemented.
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new PluginDescriptor("p", Version.of(0, 1, 0), null, Set.of(), Set.of(), null));
        assertTrue(ex.getMessage().contains("at least one SPI version"), ex.getMessage());
    }

    @Test
    void anActionOnlyDescriptorNeedsNoCapabilities() {
        // `capabilities` enumerates interaction shapes WITHIN the data-source SPI. Requiring a placebo
        // one from an action plugin would re-create the conflation the split removes.
        final PluginDescriptor d =
                PluginDescriptor.forActions("p", Version.of(1, 0, 0), Version.of(0, 1, 0));
        assertTrue(d.servesActions());
        assertFalse(d.servesData());
        assertNull(d.spiVersion());
        assertTrue(d.capabilities().isEmpty());
    }

    @Test
    void aDataSourceDescriptorStillNeedsACapabilityAndDeclaresNoActionVersion() {
        assertThrows(IllegalArgumentException.class, () -> new PluginDescriptor(
                "p", Version.of(0, 1, 0), Version.of(0, 1, 0), Set.of(), Set.of(), null));
        final PluginDescriptor d = new PluginDescriptor("p", Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE));
        assertTrue(d.servesData());
        assertFalse(d.servesActions());
        assertNull(d.actionSpiVersion());
    }

    @Test
    void anActionOnlyDescriptorCannotClaimADataSourceCapability() {
        // The inverse of "a data-source plugin must declare a capability", and the half that keeps the
        // rule from being decorative: a capability IS a data-source interaction shape, so claiming
        // SUBSCRIBE while implementing no data-source SPI is a contradiction the host would route on.
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new PluginDescriptor("p", Version.of(1, 0, 0), null,
                        Set.of(Capability.SUBSCRIBE), Set.of(), Version.of(0, 1, 0)));
        assertTrue(ex.getMessage().contains("implements none has none"), ex.getMessage());
    }

    @Test
    void actionParamsCopiesTheMapsAndTheirOptionLists() {
        final Map<String, Object> defaults = new HashMap<>(Map.of("qty", 100));
        final List<String> venues = new ArrayList<>(List.of("XNAS"));
        final Map<String, List<String>> options = new HashMap<>(Map.of("venue", venues));

        final ActionPlugin.ActionParams answer = ActionPlugin.ActionParams.of(defaults, options);
        defaults.put("qty", 999);
        venues.add("XLON");
        options.remove("venue");

        // The host validates this answer against the command's schema and then encodes it. A shared
        // collection would make the validated value and the encoded value two different things.
        assertEquals(100, answer.defaults().get("qty"));
        assertEquals(List.of("XNAS"), answer.options().get("venue"));
    }

    @Test
    void actionParamsTreatsNullMapsAsNone() {
        final ActionPlugin.ActionParams answer = new ActionPlugin.ActionParams(null, null, null, null);
        assertTrue(answer.defaults().isEmpty());
        assertTrue(answer.options().isEmpty());
        assertFalse(answer.isFailure());
        assertTrue(ActionPlugin.ActionParams.failed("NOPE", "no").isFailure());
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
