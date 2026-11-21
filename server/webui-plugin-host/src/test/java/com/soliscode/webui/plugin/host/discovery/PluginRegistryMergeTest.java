/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PluginRegistry#merge} and the empty-path guard, in the module that owns them.
 *
 * <p>Both are exercised end-to-end by the monolith's {@code PluginDirectoryDiscoveryTest}, and that is not
 * a substitute: it is a seven-second Spring context in a different module, so {@code mvn verify -pl
 * server/webui-plugin-host} would prove nothing about the only public API this module gained. A rule whose
 * javadoc argues it belongs here so it is stated once should be tested here too.
 */
class PluginRegistryMergeTest {

    @Test
    void bundledComeFirstAndDiscoveredAreAppended() {
        final PluginRegistry merged = PluginRegistry.merge(
                PluginRegistry.of(List.of(plugin(Bundled.class))),
                PluginRegistry.of(List.of(plugin(Discovered.class))));

        assertEquals(List.of("test.bundled", "test.discovered"),
                merged.all().stream().map(DiscoveredPlugin::pluginId).toList(),
                "bundled first, so status and iteration order stay stable");
        assertTrue(merged.contains("test.bundled"));
        assertTrue(merged.contains("test.discovered"));
    }

    @Test
    void eitherSideMayBeEmpty() {
        final PluginRegistry empty = PluginRegistry.of(List.of());
        assertEquals(1, PluginRegistry.merge(PluginRegistry.of(List.of(plugin(Bundled.class))), empty).size());
        assertEquals(1, PluginRegistry.merge(empty, PluginRegistry.of(List.of(plugin(Discovered.class)))).size());
        assertEquals(0, PluginRegistry.merge(empty, empty).size());
    }

    /**
     * A collision refuses, and the message names WHICH SIDE each id came from.
     *
     * <p>{@code of()} says only {@code duplicate pluginId 'x'}, which is enough when an operator controls
     * both sides. Here they control the directory and not the bundled set, so "duplicate" alone sends them
     * looking for a second jar that does not exist.
     */
    @Test
    void aBundledIdSuppliedAsAJarRefusesAndSaysWhichIsWhich() {
        final PluginRegistry bundled = PluginRegistry.of(List.of(plugin(Bundled.class)));
        final PluginRegistry sameId = PluginRegistry.of(List.of(plugin(BundledAgain.class)));

        final PluginLoadException refusal =
                assertThrows(PluginLoadException.class, () -> PluginRegistry.merge(bundled, sameId));

        assertTrue(refusal.getMessage().contains("test.bundled"), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("bundled"),
                "the operator cannot act without knowing which side: " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("remove the jar"),
                "says what to fix: " + refusal.getMessage());
    }

    /** The discovered side must not silently win — that would be replace, which is what merge exists to avoid. */
    @Test
    void aCollisionRefusesRatherThanLettingTheJarWin() {
        final PluginRegistry bundled = PluginRegistry.of(List.of(plugin(Bundled.class)));
        final PluginRegistry sameId = PluginRegistry.of(List.of(plugin(BundledAgain.class)));
        assertThrows(PluginLoadException.class, () -> PluginRegistry.merge(bundled, sameId));
        assertEquals(Bundled.class, bundled.find("test.bundled").orElseThrow().pluginClass(),
                "the bundled registry is untouched by a failed merge");
    }

    /**
     * An empty path is refused rather than scanned.
     *
     * <p>{@code Path.of("")} is the process working directory and {@code Files.isDirectory} returns true for
     * it, so without this an empty configured value loads whatever {@code *.jar} happens to sit wherever the
     * server was started from.
     */
    @Test
    void anEmptyPathIsRefusedRatherThanScanningTheWorkingDirectory() {
        final PluginLoadException refusal =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(Path.of("")));
        assertTrue(refusal.getMessage().contains("working directory"), refusal.getMessage());
    }

    private static DiscoveredPlugin plugin(final Class<? extends DataSourcePlugin> type) {
        try {
            return new DiscoveredPlugin(type.getDeclaredConstructor().newInstance().descriptor(), type);
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A plugin id standing in for one the host ships. */
    public static final class Bundled extends Stub {
        @Override
        public PluginDescriptor descriptor() {
            return describe("test.bundled");
        }
    }

    /** The same id arriving from the other side. */
    public static final class BundledAgain extends Stub {
        @Override
        public PluginDescriptor descriptor() {
            return describe("test.bundled");
        }
    }

    /** A plugin id only the directory supplies. */
    public static final class Discovered extends Stub {
        @Override
        public PluginDescriptor descriptor() {
            return describe("test.discovered");
        }
    }

    abstract static class Stub implements DataSourcePlugin {
        static PluginDescriptor describe(final String id) {
            return new PluginDescriptor(id, Version.of(1, 0, 0), Version.of(0, 5, 0),
                    Set.of(Capability.SNAPSHOT));
        }

        @Override
        public void init(final PluginContext context) {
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
}
