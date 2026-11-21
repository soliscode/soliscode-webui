/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Version;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Discovery + classloader-isolation contract for the plugin host (plugin-host.md §Discovery / §Testing).
 * Plugin jars are built at test time ({@link PluginJars}) so isolation is exercised for real.
 */
class PluginDiscoveryTest {

    private static final Version HOST_SPI = Version.of(0, 1, 0);

    private static final Version HOST_ACTION_SPI = Version.of(0, 1, 0);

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
        final DataSourcePlugin instance = plugin.asDataSource();
        assertEquals("acme.alpha", instance.descriptor().pluginId());
        assertNotSame(plugin.asDataSource(), instance, "a fresh instance per source");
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
                () -> PluginDiscovery.discover(dir, HOST_SPI, HOST_ACTION_SPI, getClass().getClassLoader()));
        assertTrue(ex.getMessage().contains("0.2.0"), ex.getMessage());
    }

    @Test
    void loadsWhenHostMinorIsAheadOfPlugin(@TempDir final Path dir) {
        // Additive evolution: a 0.1.0 plugin loads on a 0.2.0 host (same major, host minor ≥ plugin minor).
        PluginJars.compiledPlugin(dir, "old.jar", "acme.old.Plugin", "acme.old", "0.1.0", "x");

        final PluginRegistry registry =
                PluginDiscovery.discover(dir, Version.of(0, 2, 0), HOST_ACTION_SPI,
                        getClass().getClassLoader());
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
        assertTrue(ex.getMessage().contains("threw"), ex.getMessage());
        // The plugin's own failure, not a ServiceConfigurationError wrapping it: discovery constructs
        // probes the same way the host constructs real instances, so the operator sees the cause.
        assertInstanceOf(IllegalStateException.class, ex.getCause());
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
        assertTrue(ex.getMessage().contains("no plugin provider"), ex.getMessage());
    }

    // ---- Two SPIs, gated independently (ADR-0029 §8, #148 slice 7) ------------------------------

    @Test
    void actionOnlyJarLoadsAndServicesActions(@TempDir final Path dir) {
        PluginJars.builder(dir, "act.jar").className("acme.act.ActPlugin").pluginId("acme.act")
                .noData().actionSpi("1.0.0").marker("act").build();

        final DiscoveredPlugin plugin = PluginDiscovery.discover(dir).find("acme.act").orElseThrow();

        assertTrue(plugin.servesActions());
        assertFalse(plugin.servesData(), "an action-only plugin is NOT a data source");
        assertNull(plugin.descriptor().spiVersion(), "no data-source SPI version");
        assertEquals(Version.of(1, 0, 0), plugin.descriptor().actionSpiVersion());
        assertTrue(plugin.descriptor().capabilities().isEmpty(),
                "capabilities enumerate DATA-SOURCE interactions; an action plugin declares none");
        // Crossing the child-first boundary: the plugin class was defined by its own loader, so this
        // assignment only works because ActionPlugin is PARENT-PINNED like DataSourcePlugin. Unpin it
        // and this is a ClassCastException — the failure the whole SPI split rests on not happening.
        final ActionPlugin instance = plugin.asAction();
        assertEquals("act", instance.params(
                new ActionPlugin.ActionParamsRequest("global:#x", "", List.of())).defaults().get("marker"));
    }

    @Test
    void theActionSpiIsParentPinnedEvenWhenAJarBundlesItsOwnCopy(@TempDir final Path dir) {
        // A plugin whose shading swept the SPI in with it. Child-first loading would define the jar's
        // copy of ActionPlugin, the provider class would implement THAT, and the host's
        // `instanceof ActionPlugin` would be false for a plugin that plainly is one — the "same name,
        // different classloader" mismatch. `com.soliscode.webui.datasource.spi.` is parent-pinned to
        // prevent it; drop the prefix from PARENT_PINNED and this test fails.
        PluginJars.builder(dir, "shady.jar").className("acme.shady.ShadyPlugin").pluginId("acme.shady")
                .noData().actionSpi("1.0.0").marker("shady")
                .bundleSpiClass("com.soliscode.webui.datasource.spi.Plugin")
                .bundleSpiClass("com.soliscode.webui.datasource.spi.ActionPlugin")
                .build();

        final DiscoveredPlugin plugin = PluginDiscovery.discover(dir).find("acme.shady").orElseThrow();

        assertTrue(plugin.servesActions());
        final ActionPlugin instance = plugin.asAction();
        assertSame(ActionPlugin.class, findActionInterface(instance.getClass()),
                "the plugin must implement the HOST's ActionPlugin, not the copy in its own jar");
    }

    private static Class<?> findActionInterface(final Class<?> pluginClass) {
        for (final Class<?> iface : pluginClass.getInterfaces()) {
            if ("com.soliscode.webui.datasource.spi.ActionPlugin".equals(iface.getName())) {
                return iface;
            }
        }
        throw new AssertionError("no ActionPlugin interface on " + pluginClass);
    }

    @Test
    void oneClassInBothServiceFilesIsOnePluginWithOneLifecycle(@TempDir final Path dir) {
        PluginJars.builder(dir, "both.jar").className("acme.both.BothPlugin").pluginId("acme.both")
                .dataSpi("0.1.0").actionSpi("1.0.0").marker("both").build();

        final PluginRegistry registry = PluginDiscovery.discover(dir);

        // ONE entry, not two. ServiceLoader would happily hand back a provider from each service file;
        // two DiscoveredPlugins over one class would mean two init/start/stop sequences over one set
        // of resources, and a stop() on one leaving the other live.
        assertEquals(1, registry.size());
        final DiscoveredPlugin plugin = registry.find("acme.both").orElseThrow();
        assertTrue(plugin.servesData());
        assertTrue(plugin.servesActions());
        assertNotSame(plugin.asDataSource(), plugin.asAction(), "still a fresh instance per source");
    }

    @Test
    void anActionOnlyJarBuiltBeforeActionSpi1IsToldToRebuild(@TempDir final Path dir) {
        // Without the check, this jar has neither current service file and fails "no plugin provider
        // found", which sends the operator looking for a packaging mistake it does not have.
        PluginJars.builder(dir, "old-action.jar").className("acme.old.Plugin").pluginId("acme.old")
                .noData().actionSpi("0.1.0").preOneActionServiceFile().build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("built against the action SPI before 1.0.0"), ex.getMessage());
        assertTrue(ex.getMessage().contains(PluginDiscovery.PRE_1_0_ACTION_SERVICE_FILE), ex.getMessage());
    }

    @Test
    void aJarWithBothRolesBuiltBeforeActionSpi1IsToldToRebuild(@TempDir final Path dir) {
        // Without the check: "manifest declares SolisCode-Action-SPI-Version ... but the jar ships no
        // matching META-INF/services file". The data half is refused with it (ADR-0029's #355 amendment).
        PluginJars.builder(dir, "old-both.jar").className("acme.oldboth.Plugin").pluginId("acme.oldboth")
                .dataSpi("0.1.0").actionSpi("0.1.0").preOneActionServiceFile().build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("built against the action SPI before 1.0.0"), ex.getMessage());
    }

    @Test
    void actionServiceFileWithoutItsManifestHeaderFails(@TempDir final Path dir) {
        PluginJars.builder(dir, "hdrless.jar").className("acme.h.Plugin").pluginId("acme.h")
                .noData().actionSpi("1.0.0").manifestActionSpi(null).build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains(PluginDiscovery.ACTION_SPI_VERSION_ATTRIBUTE),
                ex.getMessage());
    }

    @Test
    void aServiceFileThatNamesNobodyIsNotAWayToPromiseAnSpiAndProvideNone(@TempDir final Path dir) {
        // The gap in checking only that the UNION of providers is non-empty: a jar with a real
        // data-source provider and an empty ActionPlugin service file passes the header gate (the
        // header and the file are both present, so the iff-rule is satisfied) and then loads as if it
        // had never promised the action SPI at all. It says it serves actions; it serves none.
        PluginJars.builder(dir, "hollow.jar").className("acme.hollow.Plugin").pluginId("acme.hollow")
                .dataSpi("0.1.0").manifestActionSpi("1.0.0").emptyActionServiceFile().build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("provides no ActionPlugin"), ex.getMessage());
    }

    @Test
    void actionManifestHeaderWithoutAServiceFileFails(@TempDir final Path dir) {
        // The mirror image: a header promising an SPI the jar never registers a provider for. Left
        // unchecked it is silent — the jar loads, serves data, and answers no action ever.
        PluginJars.builder(dir, "promise.jar").className("acme.p.Plugin").pluginId("acme.p")
                .dataSpi("0.1.0").manifestActionSpi("1.0.0").build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("ships no matching META-INF/services file"), ex.getMessage());
    }

    @Test
    void actionSpiAheadOfTheHostIsRejectedBeforeAnyClassLoads(@TempDir final Path dir) {
        PluginJars.builder(dir, "ahead.jar").className("acme.ahead.Plugin").pluginId("acme.ahead")
                .noData().actionSpi("0.9.0").build();

        final PluginLoadException ex = assertThrows(PluginLoadException.class,
                () -> PluginDiscovery.discover(dir, HOST_SPI, HOST_ACTION_SPI, getClass().getClassLoader()));
        assertTrue(ex.getMessage().contains("action SPI version 0.9.0"), ex.getMessage());
    }

    @Test
    void theTwoVersionGatesAreIndependent(@TempDir final Path dir) {
        // The point of versioning per interface: a jar whose ACTION half is ahead of the host must be
        // rejected even though its DATA half is fine — and the message must say which half. One shared
        // version number could not express this, and a bump to either SPI would invalidate both halves.
        PluginJars.builder(dir, "split.jar").className("acme.split.Plugin").pluginId("acme.split")
                .dataSpi("0.1.0").actionSpi("0.9.0").build();

        final PluginLoadException ex = assertThrows(PluginLoadException.class,
                () -> PluginDiscovery.discover(dir, HOST_SPI, HOST_ACTION_SPI, getClass().getClassLoader()));
        assertTrue(ex.getMessage().contains("action SPI"), ex.getMessage());
        assertFalse(ex.getMessage().contains("host SPI"), "the DATA half is loadable: " + ex.getMessage());
    }

    @Test
    void descriptorActionVersionDisagreeingWithTheManifestFails(@TempDir final Path dir) {
        PluginJars.builder(dir, "skew.jar").className("acme.skew.Plugin").pluginId("acme.skew")
                .noData().actionSpi("1.0.0").descriptorActionSpi("1.0.1").build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("disagrees"), ex.getMessage());
    }

    @Test
    void implementingTheActionSpiWithoutDeclaringItsVersionFails(@TempDir final Path dir) {
        // Serves data AND actions, but the descriptor mentions only the data half — so nothing tells
        // the host what action contract this plugin was built against.
        PluginJars.builder(dir, "silent.jar").className("acme.silent.Plugin").pluginId("acme.silent")
                .dataSpi("0.1.0").actionSpi("1.0.0").descriptorActionSpi(null).build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("declares no version"), ex.getMessage());
    }

    @Test
    void implementingTheActionSpiWithoutRegisteringItSkipsItsVersionGateAndFails(@TempDir final Path dir) {
        // The gap the manifest gate alone cannot close: this class IS an ActionPlugin, but the jar
        // registers it only as a data source. It would load, and the host would find an eligible action
        // servicer whose action SPI version was never checked against the host's. Discovery re-reads the
        // roles off the CLASS after loading it, which is the only place that is visible.
        PluginJars.builder(dir, "unregistered.jar").className("acme.un.Plugin").pluginId("acme.un")
                .dataSpi("0.1.0").actionSpi("1.0.0").descriptorActionSpi("1.0.0")
                .manifestActionSpi(null).actionServiceFile(false).build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("the jar declares no action SPI version"), ex.getMessage());
    }

    @Test
    void declaringAnActionVersionWithoutImplementingTheInterfaceFails(@TempDir final Path dir) {
        // A descriptor that claims a role its class cannot fill. Routing reads the descriptor, so this
        // would send action work to a class with no method to receive it.
        PluginJars.builder(dir, "claim.jar").className("acme.claim.Plugin").pluginId("acme.claim")
                .dataSpi("0.1.0").descriptorActionSpi("1.0.0").build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("does not implement that interface"), ex.getMessage());
    }

    @Test
    void twoClassesInOneJarSharingAPluginIdFail(@TempDir final Path dir) {
        // Grouping by class made a same-jar duplicate reachable: two providers, one id, one registry
        // slot — the second would silently replace the first.
        PluginJars.builder(dir, "twin.jar").className("acme.twin.Plugin").pluginId("acme.twin")
                .dataSpi("0.1.0").secondProvider("acme.twin.OtherPlugin").build();

        final PluginLoadException ex =
                assertThrows(PluginLoadException.class, () -> PluginDiscovery.discover(dir));
        assertTrue(ex.getMessage().contains("acme.twin"), ex.getMessage());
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
