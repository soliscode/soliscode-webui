/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Packaging IT (#46): the {@code -plugin} shaded jar is discoverable by the real host {@link PluginDiscovery},
 * loaded in an isolated child-first classloader, instantiable, and — critically — carries its bundled
 * PostgreSQL JDBC driver INSIDE the jar (so it resolves child-first under isolation, which is why
 * {@link SqlPlugin} registers the driver explicitly). Runs under Failsafe (post-{@code package}).
 */
class SqlPluginPackagingIT {

    private static final String PLUGIN_ID = "soliscode.sql";

    @Test
    void theShadedJarIsDiscoverableWithItsBundledDriver(@TempDir final Path pluginDir) throws Exception {
        final Path jar = shadedPluginJar();
        Files.copy(jar, pluginDir.resolve(jar.getFileName()));

        final PluginRegistry registry = PluginDiscovery.discover(pluginDir);

        assertTrue(registry.contains(PLUGIN_ID), "the shaded jar registers the plugin for discovery");
        final DiscoveredPlugin discovered = registry.find(PLUGIN_ID).orElseThrow();
        final ClassLoader pluginLoader = discovered.pluginClass().getClassLoader();
        assertNotSame(getClass().getClassLoader(), pluginLoader,
                "the plugin is loaded in an isolated classloader");
        // The JDBC driver is bundled IN the shaded jar (child-first), not leaked from the app classpath —
        // proven by its defining classloader being the plugin's own loader.
        final Class<?> driver = pluginLoader.loadClass("org.postgresql.Driver");
        assertSame(pluginLoader, driver.getClassLoader(),
                "the PostgreSQL driver is bundled in the shaded plugin jar, not the app classpath");
        assertNotNull(discovered.asDataSource(), "the discovered plugin is instantiable");
        assertEquals(PLUGIN_ID, discovered.asDataSource().descriptor().pluginId());
    }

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
