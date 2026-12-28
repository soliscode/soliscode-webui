/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The PACKAGED monolith carries exactly one SLF4J provider (#261).
 *
 * <p>From 2026-09-24 until #261 the boot jar carried none: a direct {@code logback-classic} declaration
 * at {@code test} scope won Maven's mediation over the compile-scope copy {@code spring-boot-starter-logging}
 * brings, so logback left the jar and the monolith's 20 SLF4J loggers wrote to the no-op logger:
 * {@code SwpEndpoint}, {@code SessionManager}, {@code AuthService}, {@code OidcTokenValidator},
 * {@code SubscriptionRejects}' forced drops, and {@code AuditGateway}'s "audit dropped" error — the
 * one signal that an audit record was lost (the records themselves go to SQL, not to a log). Classes
 * on {@code System.Logger} were unaffected, and little else was: Spring itself (commons-logging then) and
 * anything on the Log4j API route to SLF4J as well. Started, the released 0.1.1 jar never logs even
 * Boot's "Started" line — only JUL output (the plugin host, Tomcat) survives. 0.1.1 shipped that way.
 *
 * <p><strong>Why an IT on the jar, and not a unit test.</strong> Nothing on a TEST classpath can see
 * this: the test classpath had logback all along (that is what the {@code test} scope put there), so
 * every test that logs passed, and a unit test asking SLF4J for its factory would have been answered by
 * logback. Only the artifact that ships knows what it ships.
 *
 * <p><strong>Exactly one</strong>, not "at least one": two providers is the other misconfiguration —
 * SLF4J warns and binds whichever it finds first, so which logging a deployment gets depends on jar
 * order.
 */
class MonolithJarLoggingIT {

    private static final String START_CLASS = WebuiMonolithApplication.class.getName();
    private static final String PROVIDER_SERVICE = "META-INF/services/org.slf4j.spi.SLF4JServiceProvider";

    @Test
    void thePackagedJarCarriesExactlyOneSlf4jProvider() throws IOException {
        final List<String> providers = new ArrayList<>();
        try (JarFile boot = new JarFile(bootJar().toFile())) {
            final Enumeration<JarEntry> entries = boot.entries();
            while (entries.hasMoreElements()) {
                final JarEntry entry = entries.nextElement();
                if (entry.getName().startsWith("BOOT-INF/lib/") && entry.getName().endsWith(".jar")
                        && declaresProvider(boot, entry)) {
                    providers.add(entry.getName());
                }
            }
        }
        assertEquals(1, providers.size(), "SLF4J providers in the packaged monolith: " + providers
                + " — none means every SLF4J log line is discarded (#261); several means the binding"
                + " depends on jar order");
    }

    /**
     * Spring logs through the Commons Logging API, which jcl-over-slf4j supplies here in place of
     * commons-logging (ADR-0056 D3). Without the bridge the server does not start; with both, which one a
     * class gets depends on jar order.
     */
    @Test
    void thePackagedJarCarriesTheCommonsLoggingBridgeAndNotCommonsLogging() throws IOException {
        final List<String> suppliers;
        try (JarFile boot = new JarFile(bootJar().toFile())) {
            suppliers = boot.stream().map(JarEntry::getName)
                    .map(name -> name.substring(name.lastIndexOf('/') + 1))
                    .filter(name -> name.startsWith("commons-logging") || name.startsWith("jcl-over-slf4j"))
                    .toList();
        }
        assertEquals(1, suppliers.size(), "suppliers of the Commons Logging API: " + suppliers);
        assertTrue(suppliers.getFirst().startsWith("jcl-over-slf4j"),
                "the bridge supplies the Commons Logging API: " + suppliers);
    }

    private static boolean declaresProvider(final JarFile boot, final JarEntry nested) throws IOException {
        try (InputStream raw = boot.getInputStream(nested); JarInputStream jar = new JarInputStream(raw)) {
            for (JarEntry inner = jar.getNextJarEntry(); inner != null; inner = jar.getNextJarEntry()) {
                if (PROVIDER_SERVICE.equals(inner.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The repackaged boot jar, chosen by its manifest's {@code Start-Class} — what it IS, not which
     * classifiers its name lacks (#250, the same rule as {@code tools/monolith-jar.sh}). Exactly one, so
     * a stale second jar fails loudly rather than being read.
     */
    private static Path bootJar() throws IOException {
        final List<Path> jars = new ArrayList<>();
        try (Stream<Path> files = Files.list(Path.of("target"))) {
            for (final Path candidate : files.filter(p -> p.getFileName().toString().endsWith(".jar")).toList()) {
                if (START_CLASS.equals(startClassOf(candidate))) {
                    jars.add(candidate);
                }
            }
        }
        assertEquals(1, jars.size(),
                "expected exactly one runnable monolith jar in target/ (stale jar? run mvn clean): " + jars);
        return jars.get(0);
    }

    private static String startClassOf(final Path jar) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            final Manifest manifest = file.getManifest();
            return manifest == null ? null : manifest.getMainAttributes().getValue("Start-Class");
        }
    }
}
