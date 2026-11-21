/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * Reports, from every SPI method, whether its CONTEXT class loader is the one that loaded this class
 * (#221). {@link PluginContextLoaderTest} loads it in a loader of its own and drives it through the real
 * host; a crossing the host forgot to wrap writes a {@code BAD} line.
 *
 * <p>Reports through a FILE named by a system property, not a static field, and that is forced rather
 * than chosen: the test loads this class in a second loader, so the test's copy of this class and the
 * host's are different classes with different statics. A system property and a file are the only things
 * both copies can see. {@code descriptor()} settles it either way — the host calls it before any
 * context exists, so there is nothing to pass a path through.
 */
public final class ContextLoaderRecordingPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.context-loader";

    /** Where to append verdicts. Set by the test before the host builds an instance. */
    public static final String REPORT_PROPERTY = "sc.test.contextLoaderReport";

    private PluginContext context;

    public ContextLoaderRecordingPlugin() {
        record("<init>");
    }

    /**
     * One line per call: {@code <method>=ok}, or {@code <method>=BAD:<loader>} naming what was installed
     * instead. Appends, because several methods are called more than once and the count is not the point.
     */
    private static void record(final String method) {
        final ClassLoader mine = ContextLoaderRecordingPlugin.class.getClassLoader();
        final ClassLoader context = Thread.currentThread().getContextClassLoader();
        final String verdict = context == mine ? "ok" : "BAD:" + name(context);
        final String path = System.getProperty(REPORT_PROPERTY);
        if (path == null) {
            throw new IllegalStateException(REPORT_PROPERTY + " is unset; the test must set it first");
        }
        append(method + "=" + verdict);
    }

    /** Append one already-formed line. */
    private static void append(final String line) {
        final String path = System.getProperty(REPORT_PROPERTY);
        if (path == null) {
            throw new IllegalStateException(REPORT_PROPERTY + " is unset; the test must set it first");
        }
        try {
            Files.writeString(Path.of(path), line + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (final IOException e) {
            throw new IllegalStateException("could not write the context-loader report", e);
        }
    }

    private static String name(final ClassLoader loader) {
        if (loader == null) {
            return "bootstrap";
        }
        return loader.getName() == null ? loader.toString() : loader.getName();
    }

    @Override
    public PluginDescriptor descriptor() {
        record("descriptor");
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE));
    }

    @Override
    public void init(final PluginContext ctx) {
        this.context = ctx;
        record("init");
    }

    @Override
    public void start() {
        record("start");
    }

    @Override
    public void stop() {
        record("stop");
    }

    @Override
    public HealthStatus health() {
        record("health");
        return HealthStatus.up();
    }

    @Override
    public void reconfigure(final Config newConfig) {
        record("reconfigure");
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        record("subscribe");
        // A task submitted from INSIDE a wrapped call: it must see the plugin's loader too, which it
        // gets by virtual-thread inheritance rather than by the host wrapping anything. This is the leg
        // that lets the Kafka poll loop work.
        context.scheduler().execute(() -> {
            record("scheduler.task");
            listener.onRecord(RecordKey.of("k1"), FieldMap.builder().int64("n", 1L).build());
        });
        return () -> record("subscription.close");
    }

    /**
     * Records from the RESULT's methods as well as from the call. The result is the plugin's object, so
     * the host iterating and closing it is still running plugin code — which is why the host wraps the
     * whole try-with-resources rather than only the {@code snapshot(...)} call.
     */
    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        record("snapshot");
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                record("snapshotResult.rows");
                return Map.<RecordKey, FieldMap>of().entrySet().iterator();
            }

            @Override
            public boolean truncated() {
                record("snapshotResult.truncated");
                return false;
            }

            @Override
            public void close() {
                record("snapshotResult.close");
            }
        };
    }

    @Override
    public Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        record("refuseScope");
        return Optional.empty();
    }

    @Override
    public void scopeReleased(final TableSpec table, final FieldMap params) {
        record("scopeReleased");
    }
}
