package com.soliscode.webui.plugin.host.discovery;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Version;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Discovery + classloader-isolation contract for the plugin host (plugin-host.md §Discovery / §Testing).
 * Plugin jars are built at test time ({@link PluginJars}) so isolation is exercised for real.
 */
class PluginDiscoveryTest {

    private static final Version HOST_SPI = Version.of(0, 1, 0);

    @Test
    void discoversPluginAndExposesDescriptor(@TempDir final Path dir) {
        PluginJars.compiledPlugin(dir, "alpha.jar", "acme.alpha.AlphaPlugin", "acme.alpha", "0.1.0", "A");

        final PluginRegistry registry = PluginDiscovery.discover(dir);

        assertEquals(1, registry.size());
        final DiscoveredPlugin plugin = registry.find("acme.alpha").orElseThrow();
        assertEquals("acme.alpha", plugin.pluginId());
        assertEquals(Version.of(1, 0, 0), plugin.descriptor().pluginVersion());
        assertEquals(Version.of(0, 1, 0), plugin.descriptor().spiVersion());
        assertTrue(plugin.descriptor().supports(Capability.SUBSCRIBE));
    }

    @Test
    void newInstanceProducesAUsableHostSideSpiInstance(@TempDir final Path dir) {
        PluginJars.compiledPlugin(dir, "alpha.jar", "acme.alpha.AlphaPlugin", "acme.alpha", "0.1.0", "A");
        final DiscoveredPlugin plugin = PluginDiscovery.discover(dir).find("acme.alpha").orElseThrow();

        // The plugin class implements the HOST's DataSourcePlugin (parent-pinned SPI is shared, not
        // duplicated) — otherwise this assignment would throw a ClassCastException across the boundary.
        final DataSourcePlugin instance = plugin.newInstance();
        assertEquals("acme.alpha", instance.descriptor().pluginId());
        assertNotSame(plugin.newInstance(), instance, "a fresh instance per source");
    }

    @Test
    void sameClassNameInTwoJarsStaysIsolated(@TempDir final Path dir) throws Exception {
        // Identical fully-qualified class name in two jars, different identity and behaviour.
        PluginJars.compiledPlugin(dir, "one.jar", "acme.shared.Plugin", "acme.one", "0.1.0", "one");
        PluginJars.compiledPlugin(dir, "two.jar", "acme.shared.Plugin", "acme.two", "0.1.0", "two");

        final PluginRegistry registry = PluginDiscovery.discover(dir);
        assertEquals(2, registry.size());

        final Class<?> classOne = registry.find("acme.one").orElseThrow().pluginClass();
        final Class<?> classTwo = registry.find("acme.two").orElseThrow().pluginClass();
        assertEquals(classOne.getName(), classTwo.getName(), "same fully-qualified name");
        assertNotSame(classOne, classTwo, "isolated: distinct classes from distinct loaders");
        assertNotSame(classOne.getClassLoader(), classTwo.getClassLoader());

        // Behaviour differs too — each jar's bytecode, not one shadowing the other.
        assertEquals("one", classOne.getMethod("marker").invoke(classOne.getDeclaredConstructor().newInstance()));
        assertEquals("two", classTwo.getMethod("marker").invoke(classTwo.getDeclaredConstructor().newInstance()));
    }

    @Test
    void spiTypeIsSharedAcrossPlugins(@TempDir final Path dir) {
        PluginJars.compiledPlugin(dir, "one.jar", "acme.shared.Plugin", "acme.one", "0.1.0", "one");
        PluginJars.compiledPlugin(dir, "two.jar", "acme.shared.Plugin", "acme.two", "0.1.0", "two");
        final PluginRegistry registry = PluginDiscovery.discover(dir);

        // Both plugins' SUBSCRIBE capability resolves to the very same host-side enum constant — the SPI
        // package is parent-pinned, so its types are identical on both sides of the isolation boundary.
        final Capability one = registry.find("acme.one").orElseThrow().descriptor().capabilities().iterator().next();
        final Capability two = registry.find("acme.two").orElseThrow().descriptor().capabilities().iterator().next();
        assertSame(Capability.SUBSCRIBE, one);
        assertSame(one, two);
    }

    @Test
    void incompatibleMajorIsRejectedBeforeAnyClassIsTouched(@TempDir final Path dir) {
        // Incompatible manifest SPI major AND a service entry naming a class that isn't in the jar: if the
        // manifest gate runs first (as designed), the SPI-version error wins and the class is never loaded.
        PluginJars.rawJar(dir, "bad.jar", "1.0.0", "acme.missing.NotThere");

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("SPI version 1.0.0"), ex.getMessage());
        assertFalse(ex.getMessage().contains("NotThere"), "the plugin class must not have been touched");
    }

    @Test
    void compatibleMajorButHostMinorTooLowIsRejected(@TempDir final Path dir) {
        // Plugin built against SPI 0.2.0; host only offers 0.1.0 — same major but host minor < plugin minor.
        PluginJars.compiledPlugin(dir, "ahead.jar", "acme.ahead.Plugin", "acme.ahead", "0.2.0", "x");

        final PluginLoadException ex = assertThrows(PluginLoadException.class,
                () -> PluginDiscovery.discover(dir, HOST_SPI, getClass().getClassLoader()));
        assertTrue(ex.getMessage().contains("0.2.0"), ex.getMessage());
    }

    @Test
    void loadsWhenHostMinorIsAheadOfPlugin(@TempDir final Path dir) {
        // Additive evolution: a 0.1.0 plugin loads on a 0.2.0 host (same major, host minor ≥ plugin minor).
        PluginJars.compiledPlugin(dir, "old.jar", "acme.old.Plugin", "acme.old", "0.1.0", "x");

        final PluginRegistry registry =
                PluginDiscovery.discover(dir, Version.of(0, 2, 0), getClass().getClassLoader());
        assertEquals(1, registry.size());
        assertTrue(registry.contains("acme.old"));
    }

    @Test
    void duplicatePluginIdAcrossJarsFailsLoudly(@TempDir final Path dir) {
        PluginJars.compiledPlugin(dir, "a.jar", "acme.dup.PluginA", "acme.dup", "0.1.0", "a");
        PluginJars.compiledPlugin(dir, "b.jar", "acme.dup.PluginB", "acme.dup", "0.1.0", "b");

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("duplicate pluginId 'acme.dup'"), ex.getMessage());
    }

    @Test
    void unparseableManifestVersionFails(@TempDir final Path dir) {
        PluginJars.rawJar(dir, "junk.jar", "not-a-version", "acme.x.Plugin");

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("unparseable"), ex.getMessage());
        assertNotNull(ex.getCause(), "the parse failure is chained");
    }

    @Test
    void descriptorSpiVersionInconsistentWithCompatibleManifestFails(@TempDir final Path dir) {
        // Manifest says 0.1.0 (passes the gate) but the descriptor claims 1.0.0 — a mis-packaged plugin
        // whose declared routing SPI is not loadable on the host. Caught after load, before registration.
        PluginJars.compiledPlugin(dir, "lying.jar", "acme.lie.Plugin", "acme.lie", "0.1.0", "1.0.0", "x", false);

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("descriptor SPI version 1.0.0"), ex.getMessage());
    }

    @Test
    void serviceEntryNamingAMissingClassFails(@TempDir final Path dir) {
        // Manifest compatible, so the gate passes and ServiceLoader runs — but the named provider class
        // is not in the jar: surfaced loudly, not silently skipped.
        PluginJars.rawJar(dir, "broken.jar", "0.1.0", "acme.missing.NotThere");

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("service declaration"), ex.getMessage());
    }

    @Test
    void pluginConstructorThrowingFailsAtDiscovery(@TempDir final Path dir) {
        PluginJars.compiledPlugin(dir, "boom.jar", "acme.boom.Plugin", "acme.boom", "0.1.0", "0.1.0", "x", true);

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("could not construct"), ex.getMessage());
    }

    @Test
    void missingSpiManifestHeaderFails(@TempDir final Path dir) {
        PluginJars.jarWithoutSpiHeader(dir, "nohdr.jar", "acme.x.Plugin");

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains(PluginDiscovery.SPI_VERSION_ATTRIBUTE), ex.getMessage());
    }

    @Test
    void jarWithNoProviderFails(@TempDir final Path dir) {
        PluginJars.rawJar(dir, "empty.jar", "0.1.0", null);

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("no DataSourcePlugin provider"), ex.getMessage());
    }

    @Test
    void missingDirectoryFails(@TempDir final Path dir) {
        final Path missing = dir.resolve("does-not-exist");
        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(missing));
        assertTrue(ex.getMessage().contains("does not exist"), ex.getMessage());
    }

    @Test
    void emptyDirectoryYieldsEmptyRegistry(@TempDir final Path dir) throws Exception {
        Files.createDirectories(dir);
        final PluginRegistry registry = PluginDiscovery.discover(dir);
        assertEquals(0, registry.size());
        assertTrue(registry.all().isEmpty());
    }
}
