/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pull table's scheduled refresh is the HOST's, and must die with the instance it was started for.
 *
 * <p>Driven against {@link SourceRuntime} directly rather than through the host, because the path
 * that matters — {@code onDeactivate}, which the supervisor calls before a restart — is not reachable
 * from a {@code SourceHandle}. An earlier version of this test used {@code host.close()} and passed
 * against the bug: close was already cancelling, so it exercised a path the fix did not change.
 */
final class PullMaterialisationLifecycleTest {

    private final InProcTransport transport = new InProcTransport();
    private final VirtualThreadScheduler scheduler = new VirtualThreadScheduler();
    private SourceRuntime runtime;

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
        scheduler.close();
        transport.close();
        PullPlugin.CALLS.clear();
    }

    @Test
    void deactivatingTheSourceCancelsAPullTablesRefresh() throws Exception {
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ofMillis(30)));
        runtime = SourceRuntime.create(transport,
                new SourceDefinition("fs", PullPlugin.PLUGIN_ID, Map.of(), List.of(pulled)),
                false, Clock.systemUTC(), scheduler);
        runtime.start();
        runtime.onActivate(new PullPlugin());
        runtime.demandScopes(Set.of(new TableScope("files",
                FieldMap.builder().put("dir", "/home").build())));

        assertNotNull(PullPlugin.CALLS.poll(5, TimeUnit.SECONDS), "the refresh should have started");

        // The supervisor's pre-restart step. A subscription would be closed by the instance's own
        // stop(); a scheduled refresh is ours, and the plugin cannot cancel a timer it never knew
        // about — so without an explicit cancel it keeps calling snapshot on a stopped instance, and
        // every restart adds another.
        runtime.onDeactivate();
        PullPlugin.CALLS.clear();

        assertNull(PullPlugin.CALLS.poll(400, TimeUnit.MILLISECONDS),
                "a deactivated source must stop being asked for snapshots");
    }

    @Test
    void aRuntimeBuiltWithoutASchedulerRefusesAPullTableContained() throws Exception {
        // The test-only no-scheduler create: a pull scope's first read cannot be scheduled. That is a
        // refusal the open path contains (logged, scope state undone), not an exception for the caller.
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ofMillis(30)));
        runtime = SourceRuntime.create(transport,
                new SourceDefinition("fs", PullPlugin.PLUGIN_ID, Map.of(), List.of(pulled)), false);
        runtime.start();
        runtime.onActivate(new PullPlugin());
        final TableScope scope = new TableScope("files", FieldMap.builder().put("dir", "/home").build());
        runtime.demandScopes(Set.of(scope));

        assertTrue(runtime.scopeState(scope).isEmpty(), "a scope whose read was refused is not held");
        assertTrue(PullPlugin.CALLS.isEmpty(), "nothing could run the snapshot");
    }

    /** A pull plugin that records every snapshot it is asked for. */
    public static final class PullPlugin implements DataSourcePlugin {

        static final String PLUGIN_ID = "test.pull-lifecycle";
        static final LinkedBlockingQueue<String> CALLS = new LinkedBlockingQueue<>();

        public PullPlugin() {
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                    Set.of(com.soliscode.webui.datasource.spi.Capability.SNAPSHOT), Set.of(), null,
                    Set.of("dir"), Set.of());
        }

        @Override
        public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
            final String dir = request.params().has("dir") ? request.params().getString("dir") : "";
            CALLS.add(dir);
            final var rows = List.of(Map.entry(RecordKey.of(dir),
                    FieldMap.builder().put("dir", dir).build()));
            final var it = rows.iterator();
            return new SnapshotResult() {
                @Override
                public java.util.Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                    return it;
                }

                @Override
                public boolean truncated() {
                    return false;
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public void init(final PluginContext ctx) {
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
