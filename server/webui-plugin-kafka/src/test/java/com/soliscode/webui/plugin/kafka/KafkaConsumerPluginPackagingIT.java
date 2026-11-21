/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.kafka;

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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Packaging IT (#46): the {@code -plugin} shaded jar is discoverable by the real host {@link PluginDiscovery},
 * loaded in an isolated child-first classloader, instantiable, and bundles kafka-clients inside the jar.
 * Runs under Failsafe (post-{@code package}).
 */
class KafkaConsumerPluginPackagingIT {

    private static final String PLUGIN_ID = "soliscode.kafka-consumer";

    @Test
    void theShadedJarIsDiscoverableWithItsBundledClient(@TempDir final Path pluginDir) throws Exception {
        final Path jar = shadedPluginJar();
        Files.copy(jar, pluginDir.resolve(jar.getFileName()));

        final PluginRegistry registry = PluginDiscovery.discover(pluginDir);

        assertTrue(registry.contains(PLUGIN_ID), "the shaded jar registers the plugin for discovery");
        final DiscoveredPlugin discovered = registry.find(PLUGIN_ID).orElseThrow();
        final ClassLoader pluginLoader = discovered.pluginClass().getClassLoader();
        assertNotSame(getClass().getClassLoader(), pluginLoader,
                "the plugin is loaded in an isolated classloader");
        final Class<?> consumer = pluginLoader.loadClass("org.apache.kafka.clients.consumer.KafkaConsumer");
        assertSame(pluginLoader, consumer.getClassLoader(),
                "kafka-clients is bundled in the shaded plugin jar, not the app classpath");
        assertNotNull(discovered.asDataSource(), "the discovered plugin is instantiable");
        assertEquals(PLUGIN_ID, discovered.asDataSource().descriptor().pluginId());
    }

    /**
     * The jar bundles {@code slf4j-api} for kafka-clients. Isolated, that copy's provider lookup saw only
     * the plugin jar's {@code META-INF/services/} and found none, so kafka-clients logged to SLF4J's no-op
     * logger whenever the plugin came from {@code webui.plugins.dir} (#263). This JVM's host has a
     * provider (slf4j-simple), so the plugin must reach it through the host's {@code LoggerFactory}.
     * Reflective because {@code slf4j-api} is not on this module's test COMPILE path.
     */
    @Test
    void theIsolatedPluginLogsThroughTheHostsSlf4jProvider(@TempDir final Path pluginDir) throws Exception {
        final Path jar = shadedPluginJar();
        Files.copy(jar, pluginDir.resolve(jar.getFileName()));
        final ClassLoader pluginLoader =
                PluginDiscovery.discover(pluginDir).find(PLUGIN_ID).orElseThrow().pluginClass().getClassLoader();

        final Class<?> factory = Class.forName("org.slf4j.LoggerFactory", false, pluginLoader);
        assertSame(Class.forName("org.slf4j.LoggerFactory", false, getClass().getClassLoader()), factory,
                "the plugin's org.slf4j must be the host's, whose provider is visible");
        final Object loggers = factory.getMethod("getILoggerFactory").invoke(null);
        assertNotEquals("org.slf4j.helpers.NOPLoggerFactory", loggers.getClass().getName(),
                "an isolated plugin must not log to the no-op logger");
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
