package com.example.webuiplugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the SHADED JAR satisfies the load-time contract — the thing a green {@code mvn package} does
 * not.
 *
 * <p>It runs the host's real {@link PluginDiscovery} over the built jar rather than reimplementing its
 * checks, which is both shorter and strictly stronger: one call exercises the manifest-equals-descriptor
 * rule, host loadability, the services entry, the public no-arg constructor AND classloader isolation.
 * An earlier version of this file hand-rolled three assertions and silently checked only two of the four
 * — the version rule was asserted against a constant in the same source tree, so nothing related it to
 * the host at all.
 *
 * <p>Worth having rather than assumed: writing the framework's own filesystem plugin, an equivalent IT
 * caught two real defects a passing build had hidden — a missing {@code META-INF/services} entry, and a
 * POM edit that silently removed the shade plugin's activation so no jar was produced at all.
 *
 * <p>An integration test ({@code *IT}) so it runs at {@code verify}, after {@code package}. A unit test
 * would run before the jar exists.
 */
final class PluginPackagingIT {

    /**
     * The whole load-time contract in one call.
     *
     * <p>{@code discover} refuses a jar whose manifest {@code SolisCode-SPI-Version} does not EQUAL its
     * descriptor's (equality, not compatibility), one whose SPI version is not loadable on the host's
     * (same major, host minor >= plugin minor), one with no {@code META-INF/services} entry, and one
     * whose plugin class has no public no-arg constructor. A refusal is a plugin that is simply absent
     * from the registry, which is why this asserts on presence rather than on an exception.
     */
    @Test
    void theBuiltJarIsDiscoverableByTheHost(@TempDir final Path pluginDir) throws IOException {
        Files.copy(shadedJar(), pluginDir.resolve("plugin.jar"), StandardCopyOption.REPLACE_EXISTING);

        final PluginRegistry registry = PluginDiscovery.discover(pluginDir);

        for (final String id : List.of(AdminServicePlugin.PLUGIN_ID, FixMarketDataPlugin.PLUGIN_ID)) {
            final DiscoveredPlugin discovered = registry.find(id).orElseThrow(
                    () -> new AssertionError("the host refused to discover '" + id + "' from the built "
                            + "jar — check the manifest SPI version against descriptor().spiVersion(), "
                            + "the META-INF/services entry, and the public no-arg constructor"));
            assertNotNull(discovered.asDataSource(), "the discovered plugin is instantiable");
            assertEquals(id, discovered.asDataSource().descriptor().pluginId());
            assertNotSame(getClass().getClassLoader(), discovered.pluginClass().getClassLoader(),
                    "the plugin loads in its own isolated classloader, not the app's");
        }
    }

    /**
     * The SPI must NOT be inside the jar. A plugin links the host's copy; a bundled one is shadowed by
     * the child-first loader's parent pinning rather than used, so shipping it is dead weight that looks
     * like it works — until the host's SPI moves and yours does not.
     *
     * <p>Discovery cannot catch this: a jar that bundles the SPI still loads. Hence a separate case.
     */
    @Test
    void theJarDoesNotBundleTheSpi() throws IOException {
        try (JarFile jar = new JarFile(shadedJar().toFile())) {
            assertTrue(jar.stream().noneMatch(e ->
                            e.getName().startsWith("com/soliscode/webui/datasource/spi/")
                                    || e.getName().startsWith("com/soliscode/webui/common/")),
                    "the SPI and webui-common must stay out of the jar — see the scope and the shade "
                            + "excludes in the POM");
        }
    }

    /**
     * Both plugins are registered, not just the one discovery happens to find first. Discovery reads the
     * service file, so a plugin missing from it is invisible with no error anywhere.
     */
    @Test
    void everyPluginIsRegisteredForDiscovery() throws IOException {
        try (JarFile jar = new JarFile(shadedJar().toFile())) {
            final var entry = jar.getEntry(
                    "META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin");
            assertNotNull(entry, "no service file — the jar loads and registers nothing");
            final String registered;
            try (InputStream in = jar.getInputStream(entry)) {
                registered = new String(in.readAllBytes());
            }
            assertTrue(registered.contains(AdminServicePlugin.class.getName()), registered);
            assertTrue(registered.contains(FixMarketDataPlugin.class.getName()), registered);
        }
    }

    private static Path shadedJar() throws IOException {
        try (Stream<Path> jars = Files.list(Path.of("target"))) {
            final List<Path> found = jars
                    .filter(p -> p.getFileName().toString().endsWith("-plugin.jar")).toList();
            assertEquals(1, found.size(),
                    "expected exactly one shaded -plugin jar in target/ (stale jar? run mvn clean)");
            return found.get(0);
        }
    }
}
