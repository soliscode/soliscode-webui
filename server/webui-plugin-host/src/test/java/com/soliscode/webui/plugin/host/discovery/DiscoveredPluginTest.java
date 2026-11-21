/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DiscoveredPlugin#newInstance()} failure handling. Discovery instantiates a probe up front, so
 * these paths are reached by constructing {@link DiscoveredPlugin} directly over an awkward class.
 */
class DiscoveredPluginTest {

    private static final PluginDescriptor DESC = new PluginDescriptor(
            "test", Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));

    @Test
    void newInstanceMakesAFreshInstanceEachCall() {
        final DiscoveredPlugin discovered = new DiscoveredPlugin(DESC, OkPlugin.class);
        final DataSourcePlugin first = discovered.asDataSource();
        final DataSourcePlugin second = discovered.asDataSource();
        assertNotSame(first, second);
        assertInstanceOf(OkPlugin.class, first);
    }

    @Test
    void newInstanceWrapsAConstructorFailure() {
        final DiscoveredPlugin discovered = new DiscoveredPlugin(DESC, ThrowingCtorPlugin.class);
        final PluginLoadException ex = assertThrows(PluginLoadException.class, discovered::newInstance);
        assertTrue(ex.getMessage().contains("threw"), ex.getMessage());
        assertInstanceOf(IllegalStateException.class, ex.getCause());
    }

    @Test
    void newInstanceRequiresANoArgConstructor() {
        final DiscoveredPlugin discovered = new DiscoveredPlugin(DESC, NoNoArgPlugin.class);
        final PluginLoadException ex = assertThrows(PluginLoadException.class, discovered::newInstance);
        assertTrue(ex.getMessage().contains("no-arg constructor"), ex.getMessage());
    }

    @Test
    void asActionRefusesAPluginThatIsNotOne() {
        // A cast at the seam, not a ClassCastException three frames away in the caller.
        final DiscoveredPlugin discovered = new DiscoveredPlugin(DESC, OkPlugin.class);
        assertFalse(discovered.servesActions());
        final PluginLoadException ex = assertThrows(PluginLoadException.class, discovered::asAction);
        assertTrue(ex.getMessage().contains("does not implement ActionPlugin"), ex.getMessage());
    }

    @Test
    void asDataSourceRefusesAnActionOnlyPlugin() {
        final PluginDescriptor actionOnly =
                PluginDescriptor.forActions("test", Version.of(1, 0, 0), Version.of(0, 1, 0));
        final DiscoveredPlugin discovered = new DiscoveredPlugin(actionOnly, ActionOnlyPlugin.class);
        assertTrue(discovered.servesActions());
        assertFalse(discovered.servesData());
        final PluginLoadException ex = assertThrows(PluginLoadException.class, discovered::asDataSource);
        assertTrue(ex.getMessage().contains("does not implement DataSourcePlugin"), ex.getMessage());
    }

    /** An action-only plugin: no data-source half at all, which the descriptor also says. */
    static final class ActionOnlyPlugin implements ActionPlugin {
        @Override
        public PluginDescriptor descriptor() {
            return PluginDescriptor.forActions("test", Version.of(1, 0, 0), Version.of(0, 1, 0));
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
    }

    abstract static class StubPlugin implements DataSourcePlugin {
        @Override
        public PluginDescriptor descriptor() {
            return DESC;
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
    }

    static final class OkPlugin extends StubPlugin {
    }

    static final class ThrowingCtorPlugin extends StubPlugin {
        ThrowingCtorPlugin() {
            throw new IllegalStateException("ctor boom");
        }
    }

    static final class NoNoArgPlugin extends StubPlugin {
        NoNoArgPlugin(final int unused) {
        }
    }
}
