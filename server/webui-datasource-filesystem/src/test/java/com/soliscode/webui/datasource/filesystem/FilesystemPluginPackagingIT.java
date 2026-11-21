/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.filesystem;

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
 * Packaging IT (#46): the {@code -plugin} shaded jar this module builds is discoverable by the real
 * host {@link PluginDiscovery} — registered via {@code META-INF/services}, loaded in an isolated
 * child-first classloader, and instantiable.
 *
 * <p>Worth having rather than inherited: the module shipped its first build with the shade packaging
 * but NO services file, so it published a plugin jar the host could not find. It worked in the
 * monolith only because the class is preloaded there, which is precisely the shape that hides an
 * undiscoverable jar until someone deploys it out of process. This is the test that says so.
 */
class FilesystemPluginPackagingIT {

    private static final String PLUGIN_ID = "soliscode.filesystem";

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
        try (Stream<Path> files = Files.list(Path.of("target"))) {
            final List<Path> jars = files
                    .filter(path -> path.getFileName().toString().endsWith("-plugin.jar"))
                    .toList();
            assertEquals(1, jars.size(), "expected exactly one shaded -plugin jar in target/");
            return jars.get(0);
        }
    }
}
