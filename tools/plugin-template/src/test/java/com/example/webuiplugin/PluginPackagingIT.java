package com.example.webuiplugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the SHADED JAR satisfies the load-time contract — the thing a green `mvn package` does not.
 *
 * <p>Worth having rather than assumed: writing the framework's own filesystem plugin, an equivalent IT
 * caught two real defects a passing build had hidden — a missing {@code META-INF/services} entry, and a
 * POM edit that silently removed the shade plugin's activation so no jar was produced at all.
 *
 * <p>An integration test (`*IT`) so it runs at `verify`, after `package`. A unit test would run before
 * the jar exists.
 */
final class PluginPackagingIT {

    private static Path shadedJar() throws IOException {
        try (Stream<Path> jars = Files.list(Path.of("target"))) {
            final List<Path> found = jars
                    .filter(p -> p.getFileName().toString().endsWith("-plugin.jar")).toList();
            assertEquals(1, found.size(), "expected exactly one shaded -plugin jar in target/");
            return found.get(0);
        }
    }

    /**
     * The manifest version must EQUAL each descriptor's — discovery compares with {@code equals}, not a
     * compatibility check, and a mismatch refuses the jar at load with nothing earlier to warn you. The
     * POM property and the {@code Version.of(...)} constants live in different files and no compiler
     * relates them, so this assertion is the only thing that does.
     */
    @Test
    void theManifestSpiVersionMatchesEveryDescriptor() throws IOException {
        try (JarFile jar = new JarFile(shadedJar().toFile())) {
            final Manifest manifest = jar.getManifest();
            assertNotNull(manifest, "the shaded jar has no manifest");
            final String declared = manifest.getMainAttributes().getValue("SolisCode-SPI-Version");
            assertNotNull(declared, "no SolisCode-SPI-Version header — discovery requires one when a "
                    + "META-INF/services entry is present");

            assertEquals(declared, new AdminServicePlugin().descriptor().spiVersion().toString());
            assertEquals(declared, new FixMarketDataPlugin().descriptor().spiVersion().toString());
        }
    }

    /** Discovery finds a plugin through its service file; without one, the jar registers nothing. */
    @Test
    void everyPluginIsRegisteredForDiscovery() throws IOException {
        try (JarFile jar = new JarFile(shadedJar().toFile())) {
            final var entry = jar.getEntry(
                    "META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin");
            assertNotNull(entry, "no service file — the jar loads and registers nothing");
            final String registered = new String(jar.getInputStream(entry).readAllBytes());
            assertTrue(registered.contains(AdminServicePlugin.class.getName()), registered);
            assertTrue(registered.contains(FixMarketDataPlugin.class.getName()), registered);
        }
    }

    /**
     * The SPI must NOT be inside the jar. A plugin links the host's copy; a bundled one is shadowed by
     * the child-first loader's parent pinning rather than used, so shipping it is dead weight that
     * looks like it works — until the host's SPI moves and yours does not.
     */
    @Test
    void theJarDoesNotBundleTheSpi() throws IOException {
        try (JarFile jar = new JarFile(shadedJar().toFile())) {
            assertTrue(jar.stream().noneMatch(e ->
                            e.getName().startsWith("com/soliscode/webui/datasource/spi/")
                                    || e.getName().startsWith("com/soliscode/webui/common/")),
                    "the SPI and webui-common must be shade-excluded");
        }
    }
}
