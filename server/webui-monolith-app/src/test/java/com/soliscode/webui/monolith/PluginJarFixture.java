/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.HostSpi;

/**
 * Builds a loadable plugin jar in a temp directory, for the {@code webui.plugins.dir} tests.
 *
 * <p>It copies an already-compiled test class rather than invoking a compiler: the class bytes are on
 * the test classpath, so the jar is a few lines of plumbing instead of a build inside a build. The host's
 * child-first loader then loads that class from the JAR, not from the test classpath — which is the
 * point, and is why the class is deliberately also present on the classpath without that mattering.
 *
 * <p>Built here rather than reusing {@code PluginJars}: that helper is package-private in
 * {@code webui-plugin-host}'s test sources and the module publishes no test-jar. Building a reactor
 * {@code -plugin} jar instead would drag in build ordering this module does not have.
 */
final class PluginJarFixture {

    /**
     * Must EQUAL each descriptor's {@code spiVersion()} — discovery compares with {@code equals}, not for
     * compatibility. Taken from {@link HostSpi#VERSION} rather than written out, because this side is
     * host-side and has the real value; the two plugin classes cannot, since they are loaded from the jar.
     */
    static final Version SPI_VERSION = HostSpi.VERSION;

    private PluginJarFixture() {
    }

    /** A jar in {@code dir} exporting {@code pluginClass} through {@code META-INF/services}. */
    static Path writePluginJar(final Path dir, final String jarName,
            final Class<? extends DataSourcePlugin> pluginClass) throws IOException {
        final Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        // Required whenever a services entry is present, and required to EQUAL the descriptor's.
        manifest.getMainAttributes().putValue("SolisCode-SPI-Version", SPI_VERSION.toString());

        final Path jar = dir.resolve(jarName);
        Files.createDirectories(dir);
        try (OutputStream out = Files.newOutputStream(jar);
                JarOutputStream jarOut = new JarOutputStream(out, manifest)) {
            jarOut.putNextEntry(new JarEntry(
                    "META-INF/services/" + DataSourcePlugin.class.getName()));
            jarOut.write(pluginClass.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jarOut.closeEntry();

            final String classFile = pluginClass.getName().replace('.', '/') + ".class";
            jarOut.putNextEntry(new JarEntry(classFile));
            try (InputStream bytes = pluginClass.getClassLoader().getResourceAsStream(classFile)) {
                if (bytes == null) {
                    throw new IllegalStateException("no compiled class on the test classpath: " + classFile);
                }
                bytes.transferTo(jarOut);
            }
            jarOut.closeEntry();
        }
        return jar;
    }

    /** A file that is not a jar at all, for the malformed-jar refusal. */
    static Path writeCorruptJar(final Path dir, final String jarName) throws IOException {
        Files.createDirectories(dir);
        final Path jar = dir.resolve(jarName);
        Files.writeString(jar, "this is not a zip archive");
        return jar;
    }
}
