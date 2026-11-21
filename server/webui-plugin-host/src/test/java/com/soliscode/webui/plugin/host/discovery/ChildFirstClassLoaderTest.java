/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SLF4J's API is shared with the host when the host has it, decided once for all its packages (#263).
 *
 * <p>The jars hold stand-ins named {@code org.slf4j.*}, compiled here: this module has no SLF4J on any
 * classpath, which is the point of the second case — a host built on it alone must still load a plugin
 * that bundles the API. The real thing, a shaded plugin logging through the host's provider, is
 * {@code KafkaConsumerPluginPackagingIT}.
 */
class ChildFirstClassLoaderTest {

    private static final String FACTORY = "org.slf4j.LoggerFactory";

    @Test
    void aPluginBundlingSlf4jUsesTheHostsCopyWhenTheHostHasOne(@TempDir final Path dir) throws Exception {
        final Path host = jar(dir, "host", Map.of(FACTORY, factory("host")));
        final Path plugin = jar(dir, "plugin", Map.of(FACTORY, factory("plugin")));
        try (URLClassLoader hostLoader = new URLClassLoader(new URL[] {host.toUri().toURL()}, null);
                ChildFirstClassLoader loader = new ChildFirstClassLoader(
                        new URL[] {plugin.toUri().toURL()}, hostLoader)) {
            final Class<?> loaded = loader.loadClass(FACTORY);
            assertSame(hostLoader, loaded.getClassLoader(),
                    "the plugin's own LoggerFactory sees no provider: it must get the host's");
            assertEquals("host", origin(loaded));
        }
    }

    @Test
    void aPluginBundlingSlf4jKeepsItsOwnCopyWhenTheHostHasNone(@TempDir final Path dir) throws Exception {
        final Path host = jar(dir, "host", Map.of("acme.Other", "package acme; public class Other {}"));
        final Path plugin = jar(dir, "plugin", Map.of(FACTORY, factory("plugin")));
        try (URLClassLoader hostLoader = new URLClassLoader(new URL[] {host.toUri().toURL()}, null);
                ChildFirstClassLoader loader = new ChildFirstClassLoader(
                        new URL[] {plugin.toUri().toURL()}, hostLoader)) {
            final Class<?> loaded = loader.loadClass(FACTORY);
            assertSame(loader, loaded.getClassLoader(),
                    "a host with no SLF4J must not turn a plugin's bundled API into NoClassDefFoundError");
            assertEquals("plugin", origin(loaded));
        }
    }

    @Test
    void theWholePackageComesFromOnePlaceNeverSplitAcrossTheTwo(@TempDir final Path dir) throws Exception {
        // The plugin bundles a class the host's SLF4J lacks. Taking it from the plugin while
        // LoggerFactory comes from the host would split one package across two loaders.
        final Path host = jar(dir, "host", Map.of(FACTORY, factory("host")));
        final Path plugin = jar(dir, "plugin", Map.of(FACTORY, factory("plugin"),
                "org.slf4j.OnlyInPlugin", "package org.slf4j; public class OnlyInPlugin {}"));
        try (URLClassLoader hostLoader = new URLClassLoader(new URL[] {host.toUri().toURL()}, null);
                ChildFirstClassLoader loader = new ChildFirstClassLoader(
                        new URL[] {plugin.toUri().toURL()}, hostLoader)) {
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass("org.slf4j.OnlyInPlugin"));
        }
    }

    @Test
    void otherBundledLibrariesStayChildFirst(@TempDir final Path dir) throws Exception {
        final String lib = "acme.lib.Thing";
        final Path host = jar(dir, "host", Map.of(FACTORY, factory("host"),
                lib, "package acme.lib; public class Thing {}"));
        final Path plugin = jar(dir, "plugin", Map.of(lib, "package acme.lib; public class Thing {}"));
        try (URLClassLoader hostLoader = new URLClassLoader(new URL[] {host.toUri().toURL()}, null);
                ChildFirstClassLoader loader = new ChildFirstClassLoader(
                        new URL[] {plugin.toUri().toURL()}, hostLoader)) {
            assertSame(loader, loader.loadClass(lib).getClassLoader(),
                    "sharing SLF4J must not widen into sharing everything the host also has");
        }
    }

    @Test
    void anSlf4jArtifactOutsideTheApiStaysThePlugins(@TempDir final Path dir) throws Exception {
        // `org.slf4j.bridge` is jul-to-slf4j, not slf4j-api: a plugin may bundle it on a host without it.
        // Matching on the `org.slf4j.` PREFIX would send it strictly to the host and fail.
        final String bridge = "org.slf4j.bridge.Bridge";
        final Path host = jar(dir, "host", Map.of(FACTORY, factory("host")));
        final Path plugin = jar(dir, "plugin", Map.of(bridge, "package org.slf4j.bridge; public class Bridge {}"));
        try (URLClassLoader hostLoader = new URLClassLoader(new URL[] {host.toUri().toURL()}, null);
                ChildFirstClassLoader loader = new ChildFirstClassLoader(
                        new URL[] {plugin.toUri().toURL()}, hostLoader)) {
            assertSame(loader, loader.loadClass(bridge).getClassLoader());
        }
    }

    private static String factory(final String origin) {
        return "package org.slf4j; public class LoggerFactory {"
                + " public static String origin() { return \"" + origin + "\"; } }";
    }

    private static String origin(final Class<?> factory) throws ReflectiveOperationException {
        return (String) factory.getMethod("origin").invoke(null);
    }

    /** Compiles {@code sources} (binary name → source) and jars the classes as {@code <name>.jar}. */
    private static Path jar(final Path dir, final String name, final Map<String, String> sources)
            throws IOException {
        final Path src = Files.createDirectories(dir.resolve(name + "-src"));
        final Path classes = Files.createDirectories(dir.resolve(name + "-classes"));
        final List<String> args = new ArrayList<>(List.of("-d", classes.toString()));
        for (final Map.Entry<String, String> source : sources.entrySet()) {
            final Path file = src.resolve(source.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            args.add(file.toString());
        }
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, compiler.run(null, null, null, args.toArray(String[]::new)), "fixture compile");
        final Path jar = dir.resolve(name + ".jar");
        try (OutputStream raw = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(raw);
                Stream<Path> files = Files.walk(classes)) {
            for (final Path file : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
        assertTrue(Files.size(jar) > 0);
        return jar;
    }
}
