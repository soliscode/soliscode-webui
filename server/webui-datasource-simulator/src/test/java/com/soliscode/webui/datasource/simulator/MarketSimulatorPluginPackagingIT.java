/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Packaging IT (#46): the {@code -plugin} shaded jar this module builds is discoverable by the real host
 * {@link PluginDiscovery} — registered via {@code META-INF/services}, carrying a {@code SolisCode-SPI-Version}
 * manifest that matches the descriptor and is loadable on the host, loaded in an isolated child-first
 * classloader, and instantiable. Runs under Failsafe (post-{@code package}) so the shaded jar exists.
 */
class MarketSimulatorPluginPackagingIT {

    private static final String PLUGIN_ID = "soliscode.market-simulator";

    @Test
    void theShadedJarIsDiscoverableAndInstantiable(@TempDir final Path pluginDir) throws Exception {
        final Path jar = shadedPluginJar();
        Files.copy(jar, pluginDir.resolve(jar.getFileName()));

        final PluginRegistry registry = PluginDiscovery.discover(pluginDir);

        assertTrue(registry.contains(PLUGIN_ID), "the shaded jar registers the plugin for discovery");
        final DiscoveredPlugin discovered = registry.find(PLUGIN_ID).orElseThrow();
        // Isolation: the plugin class comes from the jar's own child-first loader, not this test's classpath.
        assertNotSame(getClass().getClassLoader(), discovered.pluginClass().getClassLoader(),
                "the plugin is loaded in an isolated classloader");
        final DataSourcePlugin instance = discovered.asDataSource();
        assertNotNull(instance, "the discovered plugin is instantiable");
        assertEquals(PLUGIN_ID, instance.descriptor().pluginId());
    }

    /** The single {@code *-plugin.jar} maven-shade produced in this module's {@code target} dir. */
    private static Path shadedPluginJar() throws IOException {
        final List<Path> jars;
        try (Stream<Path> files = Files.list(Path.of("target"))) {
            jars = files.filter(p -> p.getFileName().toString().endsWith("-plugin.jar")).toList();
        }
        assertEquals(1, jars.size(),
                "expected exactly one *-plugin.jar in target/ (stale jar? run mvn clean): " + jars);
        return jars.get(0);
    }
}
