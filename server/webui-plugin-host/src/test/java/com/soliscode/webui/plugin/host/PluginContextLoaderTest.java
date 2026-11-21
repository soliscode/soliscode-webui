/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.call.PluginCall;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.inproc.InProcTransport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The host runs plugin code with the PLUGIN's loader installed as the context loader (#221), at every
 * crossing — so a plugin that bundles a library resolving classes by name finds them.
 *
 * <p><strong>What this checks, exactly.</strong> The fix wraps calls rather than the instance
 * ({@link PluginCall} says why), and nothing in the language makes the next crossing remember to. The
 * plugin reports from every method it has, and the assertion is that the report holds <em>no</em>
 * {@code BAD} line — so within the flow this test drives, a crossing the host forgot shows up whether
 * or not the test was written with that crossing in mind.
 *
 * <p><strong>The flow it drives, and the limit of the claim.</strong> Eight crossings: construction,
 * {@code init}, {@code start}, {@code health}, {@code subscribe}, a task the plugin submits from inside
 * {@code subscribe} (the inherited-loader leg the Kafka poll loop relies on), {@code Subscription.close}
 * and {@code stop}. <strong>Six are wrapped but NOT driven here</strong>: {@code snapshot} and
 * {@code scopeReleased} need a pull table, {@code refuseScope} a scoped one, {@code reconfigure} a
 * config patch, {@code execute} a command route, and {@code params} lives in
 * {@code webui-monolith-app}, out of this module's reach. An earlier version of this file drove only
 * the lifecycle and claimed the whole enumeration — the Codex MR review caught that, and the fix was
 * both to drive more of it and to stop claiming the rest.
 *
 * <p><strong>Why a second class loader, and why it is not optional.</strong> A test plugin on the app
 * classpath has the app loader, which is also the test thread's context loader — so "the context loader
 * is the plugin's loader" would hold with the fix deleted, and the test would prove nothing. That is
 * exactly why no existing test caught this: `webui-plugin-kafka` has kafka-clients at compile scope, so
 * in its own JVM the context loader could always see every Kafka class. {@link Isolating} re-defines
 * the recording plugin from its own bytes, giving it a loader of its own while the SPI types still come
 * from the parent — the same shape as the production child-first loader for the one property under test.
 *
 */
class PluginContextLoaderTest {

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
        transport.close();
        System.clearProperty(ContextLoaderRecordingPlugin.REPORT_PROPERTY);
    }

    /**
     * Gives one class a loader of its own. Parent-first for everything else, so the SPI types the
     * plugin implements are still the host's single copy — which is what
     * {@code ChildFirstClassLoader.PARENT_PINNED} guarantees in production.
     */
    private static final class Isolating extends ClassLoader {

        Isolating(final ClassLoader parent) {
            super("isolating-test-loader", parent);
        }

        Class<?> redefine(final Class<?> type) throws IOException {
            final String resource = type.getName().replace('.', '/') + ".class";
            final byte[] bytes;
            try (InputStream in = getParent().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IOException("no bytes for " + resource);
                }
                bytes = in.readAllBytes();
            }
            return defineClass(type.getName(), bytes, 0, bytes.length);
        }
    }

    /**
     * The INBOUND edge: host code a plugin calls runs under the HOST's loader, not the plugin's.
     *
     * <p>The negative direction, and the design gate was right that without it the change ships green
     * while leaking the other way. A plugin's delivery thread carries the plugin's loader, so an
     * unwrapped listener would run the host's whole ingest path — and in the monolith its Spring and
     * Jackson — under a plugin's loader.
     */
    @Test
    void theHostsListenerRunsUnderTheHostsLoaderEvenWhenCalledFromAPluginThread() {
        final ClassLoader original = Thread.currentThread().getContextClassLoader();
        final ClassLoader pretendPlugin = new Isolating(original);
        final AtomicReference<ClassLoader> seen = new AtomicReference<>();
        final SubscriptionListener wrapped = SourceRuntime.onHostLoader(new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                seen.set(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
            }

            @Override
            public void onDelete(final RecordKey key) {
            }

            @Override
            public void onClear() {
            }
        });
        try {
            Thread.currentThread().setContextClassLoader(pretendPlugin);
            wrapped.onRecord(RecordKey.of("k"), FieldMap.builder().int64("n", 1L).build());
            assertSame(PluginCall.class.getClassLoader(), seen.get(),
                    "the host's listener must see the HOST's loader, whoever called it");
            assertSame(pretendPlugin, Thread.currentThread().getContextClassLoader(),
                    "...and the caller's loader is put back, because the caller is the plugin's thread");
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    /**
     * A {@code null} caller loader is restored, because {@code null} is a legal context loader.
     *
     * <p>The defect the Codex MR review found: the scope used {@code null} as its "nothing to restore"
     * sentinel, so a thread that entered with the bootstrap loader had the plugin's installed and never
     * taken off again. Pinned here because nothing on a happy path has a null context loader, so no
     * other test in this file can see it.
     */
    @Test
    void aNullCallerLoaderIsRestored() {
        final ClassLoader original = Thread.currentThread().getContextClassLoader();
        final ClassLoader pretendPlugin = new Isolating(original);
        try {
            Thread.currentThread().setContextClassLoader(null);
            try (PluginCall.Scope scope = PluginCall.scope(pretendPlugin)) {
                assertSame(pretendPlugin, Thread.currentThread().getContextClassLoader(),
                        "the plugin's loader must be installed even over a null caller");
            }
            assertNull(Thread.currentThread().getContextClassLoader(),
                    "...and null must be put back, or the plugin's loader is stuck on this thread");
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    /** {@code hostScope} installs the host's own loader and restores exactly what it displaced. */
    @Test
    void hostScopeInstallsTheHostLoaderAndRestoresTheCallers() {
        final ClassLoader original = Thread.currentThread().getContextClassLoader();
        final ClassLoader pretendPlugin = new Isolating(original);
        try {
            Thread.currentThread().setContextClassLoader(pretendPlugin);
            try (PluginCall.Scope scope = PluginCall.hostScope()) {
                assertSame(PluginCall.class.getClassLoader(),
                        Thread.currentThread().getContextClassLoader());
            }
            assertSame(pretendPlugin, Thread.currentThread().getContextClassLoader());
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    /**
     * Wait for a line starting with {@code prefix}, so an async crossing is awaited, not assumed.
     *
     * <p>Parks between polls rather than spinning. A first version used {@code Thread.onSpinWait()},
     * which reads the file as fast as a core allows; the full-module run then failed a timing-sensitive
     * neighbour ({@code ScopeInvalidationTest}'s 10s leading-read await) that passes alone, and burning
     * a core for up to ten seconds is a plausible cause whether or not it was that one. A park rather
     * than the banned sleeping call, and the ban's intent is honoured rather than dodged: it is about a
     * fixed delay standing in for synchronisation, and this has a condition and a deadline, waiting on
     * a file that a class in another loader writes — which no latch can reach across.
     */
    private static void awaitLine(final Path report, final String prefix) throws Exception {
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(report)
                    && Files.readAllLines(report).stream().anyMatch(line -> line.startsWith(prefix))) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
        throw new AssertionError("no '" + prefix + "' verdict within 10s; recorded: "
                + (Files.exists(report) ? Files.readAllLines(report) : List.of()));
    }

    @Test
    void everyCrossingRunsUnderThePluginsOwnLoader(@TempDir final Path dir) throws Exception {
        final Path report = dir.resolve("context-loader.txt");
        System.setProperty(ContextLoaderRecordingPlugin.REPORT_PROPERTY, report.toString());

        @SuppressWarnings("unchecked")
        final Class<? extends Plugin> isolated = (Class<? extends Plugin>)
                new Isolating(getClass().getClassLoader()).redefine(ContextLoaderRecordingPlugin.class);
        assertNotSame(ContextLoaderRecordingPlugin.class, isolated,
                "the plugin must be a DIFFERENT class in a DIFFERENT loader, or this test cannot fail");
        assertNotSame(getClass().getClassLoader(), isolated.getClassLoader(),
                "...and its loader must not be the one this thread already carries");

        final PluginDescriptor descriptor = new PluginDescriptor(ContextLoaderRecordingPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, isolated))), transport,
                Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());

        final SourceHandle handle = host.startSource(new SourceDefinition("s1",
                ContextLoaderRecordingPlugin.PLUGIN_ID, Map.of(),
                List.of(TableSpec.of("table.ctx", List.of("k")))));
        // The supervisor's first health check runs inside startSource, so init, start and health have
        // all crossed by the time this returns.
        assertEquals(SupervisionState.RUNNING, handle.state());
        // Demand is what opens the plugin subscription, so without it `subscribe` — the crossing the
        // whole issue is about — is never reached. The Codex MR review caught that this test asserted
        // over the lifecycle alone and so could pass with subscribe unwrapped.
        handle.demand(Set.of("table.ctx"));
        awaitLine(report, "subscribe=");
        // stop() is fire-and-forget on the source's scheduler, and host.close() shuts that scheduler
        // down — so AWAIT the verdict rather than read after closing. An earlier version did the latter
        // and passed on a race it did not know it was running.
        // Dropping demand RELEASES the scope, which is what closes the plugin's Subscription — not
        // stopping the source, where the plugin's own `stop()` is the teardown signal. Reaching this
        // crossing at all took finding that out.
        handle.demand(Set.of());
        awaitLine(report, "subscription.close=");
        host.stopSource("s1");
        awaitLine(report, "stop=");
        host.close();
        host = null;

        final List<String> lines = Files.readAllLines(report);
        assertFalse(lines.isEmpty(), "the plugin recorded nothing, so nothing was asserted");
        final List<String> bad = lines.stream().filter(line -> line.contains("BAD")).toList();
        assertTrue(bad.isEmpty(), () -> "these crossings ran under the wrong loader: " + bad);
        // Name the ones this run is known to reach, so a host change that stops calling them is a
        // failure rather than a quietly smaller report.
        for (final String method : List.of("init", "start", "health", "subscribe", "scheduler.task",
                "subscription.close", "stop")) {
            assertTrue(lines.contains(method + "=ok"),
                    () -> "no verdict for " + method + "; recorded: " + lines);
        }
    }
}
