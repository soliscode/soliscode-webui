/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Running an ACTION-ONLY plugin (ADR-0029 §8, #148 slice 7).
 *
 * <p>A "source" in this host is really a <strong>configured plugin instance</strong>: it is where a
 * plugin gets its lifecycle, its config and its id — and the id is what a command's {@code source}
 * names. So a plugin that serves no data must still be startable this way, or the SPI's whole promise
 * (a plugin need not declare itself a command-capable data source to service an action) is unreachable
 * and the interface only ever works for plugins that already had a data-source half.
 */
class ActionOnlySourceTest {

    private static final String PLUGIN_ID = "test.action-only";

    private final InProcTransport transport = new InProcTransport();

    private DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
        transport.close();
    }

    private DefaultPluginHost hostOver(final DiscoveredPlugin... plugins) {
        host = new DefaultPluginHost(PluginRegistry.of(List.of(plugins)), transport, Clock.systemUTC(),
                RestartPolicy::defaults, SupervisionConfig.defaults());
        return host;
    }

    private static DiscoveredPlugin actionOnly() {
        return new DiscoveredPlugin(
                PluginDescriptor.forActions(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0)),
                ActionOnlyTestPlugin.class);
    }

    @Test
    void anActionOnlyPluginRunsAsASourceAndIsResolvableAsAnActionPlugin() {
        final DefaultPluginHost pluginHost = hostOver(actionOnly());

        pluginHost.startSource(new SourceDefinition("src.actions", PLUGIN_ID, Map.of(), List.of()));

        // Reachable AS an ActionPlugin: the accessor is typed to the supertype since §8, and a
        // DataSourcePlugin-typed one could not return this instance at all.
        final Plugin running = pluginHost.activePlugin("src.actions").orElseThrow();
        final ActionPlugin plugin = assertInstanceOf(ActionPlugin.class, running);
        assertEquals("ok", plugin.params(
                new ActionPlugin.ActionParamsRequest("global:#x", "", List.of())).defaults().get("marker"));
    }

    @Test
    void anActionOnlyPluginCannotBeGivenTables() {
        // Serving no data is legal; serving no data while declaring TABLES is the operator mistake,
        // and it fails at configuration rather than as a per-table open failure later.
        final DefaultPluginHost pluginHost = hostOver(actionOnly());

        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> pluginHost.startSource(new SourceDefinition("src.bad", PLUGIN_ID, Map.of(),
                        List.of(TableSpec.of("table.a", List.of("k"))))));

        assertTrue(ex.getMessage().contains("cannot declare tables"), ex.getMessage());
    }

    /** No data-source half at all: no capabilities, no tables, one lifecycle. */
    public static final class ActionOnlyTestPlugin implements ActionPlugin {

        @Override
        public PluginDescriptor descriptor() {
            return PluginDescriptor.forActions(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0));
        }

        @Override
        public void init(final PluginContext ctx) {
            assertEquals("src.actions", ctx.sourceId(), "an action plugin gets a real source context");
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

        @Override
        public ActionParams params(final ActionParamsRequest request) {
            return ActionParams.of(Map.of("marker", "ok"), Map.of());
        }
    }
}
