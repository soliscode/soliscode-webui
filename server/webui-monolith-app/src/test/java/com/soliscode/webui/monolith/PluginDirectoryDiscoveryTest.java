/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.webui.plugin.host.discovery.PluginLoadException;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code webui.plugins.dir}: the monolith loads plugin jars from a directory and MERGES them with the
 * bundled set (#206).
 *
 * <p>Asserted by booting a real context, not against {@code PluginDiscovery}. A unit test at that
 * altitude is green with this feature unimplemented — {@code PluginDiscoveryTest} already covers the
 * discovery machinery, and it covered it before anything called it. What is under test here is the
 * call and the merge.
 *
 * <p><strong>Not the placement.</strong> An earlier version of this javadoc claimed it was, and that was
 * wrong: every refusal is raised inside the discovery call or inside {@code PluginRegistry.merge}, so
 * moving the call later left all of these green. The ordering is structural instead — discovery happens in
 * {@code MarketDataBackend}'s CONSTRUCTOR — which is a guarantee a test does not have to make.
 *
 * <p>This class closes several raw Spring contexts in the shared test JVM, which is new in this module.
 * Several services set a static {@code instance} in {@code @PostConstruct} without clearing it in
 * {@code @PreDestroy}, so a later test reusing a cached context could in principle read a static pointing
 * at a closed one. Not reproducible in any run order tried — filed rather than guessed at.
 *
 * <p>Each case starts its own context rather than using {@code @SpringBootTest}, because the property
 * has to differ per case and a refusal must be observable as a failed startup.
 */
class PluginDirectoryDiscoveryTest {

    /**
     * A blank property means no discovery — and the guard is load-bearing, not tidiness.
     *
     * <p>{@code Path.of("")} is the process WORKING DIRECTORY and {@code Files.isDirectory(Path.of(""))}
     * returns {@code true}, so without the {@code isBlank()} check the server would scan its own working
     * directory for {@code *.jar} and load whatever it found.
     *
     * <p>Passed explicitly rather than omitted, and that is not pedantry: {@code Environment} resolves
     * {@code webui.plugins.dir} from {@code WEBUI_PLUGINS_DIR} through relaxed binding — which the
     * adapter's own {@code application.yaml} binds — so on a machine with that variable exported, omitting
     * the argument made this case fail for a reason unrelated to the code under test. A command-line arg
     * outranks the environment.
     */
    @Test
    void aBlankPropertyTouchesNoDirectoryAndStartsNormally() {
        try (ConfigurableApplicationContext context = boot("webui.plugins.dir=")) {
            assertNotNull(context.getBean(MarketDataBackend.class), "the backend started");
        }
    }

    @Test
    void anEmptyDirectoryIsNotAFailure(@TempDir final Path pluginDir) {
        try (ConfigurableApplicationContext context = boot("webui.plugins.dir=" + pluginDir)) {
            assertNotNull(context.getBean(MarketDataBackend.class), "an empty directory serves bundled only");
        }
    }

    /**
     * The ACCEPT direction: a well-formed jar must load without refusing anything.
     *
     * <p>Stated plainly because it matters: <strong>this case does not fail if the feature is removed</strong>
     * — with no discovery the jar is simply never read and the context starts anyway. Mutation-checked, and
     * kept deliberately rather than by oversight. What it guards is the other way round: with discovery
     * present, a valid jar must not take the server down. Three of the four refusals below are easy to write
     * so broadly that they also reject good input, and nothing else here would notice.
     *
     * <p>That the jar is genuinely LOADED is proven by
     * {@link #aJarClaimingABundledIdRefusesAndNamesBothSides}, whose refusal is unreachable unless the jar's
     * plugin id was read out of the jar.
     */
    @Test
    void aWellFormedJarIsAcceptedAndDoesNotBreakStartup(@TempDir final Path pluginDir) throws IOException {
        PluginJarFixture.writePluginJar(pluginDir, "discovered.jar", DiscoverableTestPlugin.class);
        try (ConfigurableApplicationContext context = boot("webui.plugins.dir=" + pluginDir)) {
            assertNotNull(context.getBean(MarketDataBackend.class),
                    "a jar in the plugin directory loads and the context starts");
        }
    }

    /**
     * The merge proof, and it has to be the negative one: there is no accessor for a host's registry
     * ({@code DefaultPluginHost.registry} is private with no getter, and {@code status()} lists started
     * sources, not registered plugins), and adding a seam to observe a registry would test the seam.
     *
     * <p>So: a jar claiming a BUNDLED id must refuse. That is only reachable if the bundled plugins are
     * still in the merged registry — had discovery replaced it the way {@code loadPlugins} does, this
     * jar would load quietly and the bundled system source would be gone.
     *
     * <p>It carries the other half too: the refusal cannot fire unless the jar's plugin id was read out of
     * the jar, so this is also what proves a discovered plugin reaches the registry at all.
     */
    @Test
    void aJarClaimingABundledIdRefusesAndNamesBothSides(@TempDir final Path pluginDir) throws IOException {
        PluginJarFixture.writePluginJar(pluginDir, "colliding.jar", CollidingTestPlugin.class);
        final String message = refusalMessage(pluginDir);
        assertTrue(message.contains(CollidingTestPlugin.PLUGIN_ID), message);
        assertTrue(message.contains("bundled"), "the operator cannot act without knowing which side: " + message);
        assertTrue(message.contains("remove the jar"), "says what to fix: " + message);
    }

    @Test
    void aMissingDirectoryRefusesAndNamesThePath(@TempDir final Path parent) {
        final Path missing = parent.resolve("not-there");
        final String message = refusalMessage(missing);
        assertTrue(message.contains(missing.toString()), message);
        assertTrue(message.contains("does not exist"), message);
    }

    /** A path that IS there but is a file: a misconfigured property, not a missing deployment step. */
    @Test
    void aPathThatIsAFileSaysSoRatherThanDoesNotExist(@TempDir final Path parent) throws IOException {
        final Path file = Files.writeString(parent.resolve("plugins"), "not a directory");
        final String message = refusalMessage(file);
        assertTrue(message.contains("not a directory"),
                "'does not exist' would send the operator looking in the wrong place: " + message);
        assertTrue(message.contains(file.toString()), message);
    }

    @Test
    void aMalformedJarRefusesAndNamesTheJar(@TempDir final Path pluginDir) throws IOException {
        final Path jar = PluginJarFixture.writeCorruptJar(pluginDir, "broken.jar");
        final String message = refusalMessage(pluginDir);
        assertTrue(message.contains(jar.getFileName().toString()),
                "names the jar the operator must fix: " + message);
    }

    /** The refusal reaches the caller as a failed startup, which is the property under test. */
    private static String refusalMessage(final Path pluginDir) {
        final RuntimeException failure = assertThrows(RuntimeException.class,
                () -> boot("webui.plugins.dir=" + pluginDir).close(),
                "a bad plugin set must refuse at boot, not at first use");
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof PluginLoadException) {
                return cause.getMessage();
            }
        }
        throw new AssertionError("no PluginLoadException in the cause chain", failure);
    }

    private static ConfigurableApplicationContext boot(final String... properties) {
        final SpringApplication application = new SpringApplication(WebuiMonolithApplication.class);
        application.setAdditionalProfiles("dev");
        final String[] args = new String[properties.length + 1];
        args[0] = "--server.port=0";
        for (int i = 0; i < properties.length; i++) {
            args[i + 1] = "--" + properties[i];
        }
        return application.run(args);
    }
}
