/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A pull source whose answer can be CUT — the fixture the `SUB_STATE` wire path needs.
 *
 * <p>No bundled source truncates: the market simulator pushes, and the system plugin's threads table
 * says outright that a process's threads are tens of rows. So the only way to exercise `incomplete`
 * through the real session is to bring a source that does, which is what this is. It is preloaded via
 * {@link MarketDataBackend#registerPluginForTest} because the monolith's registry is a fixed list
 * rather than discovered jars.
 *
 * <p>Deliberately a REAL plugin driven by the REAL materialisation: the alternative — reaching into
 * the session with a hand-made state — would start one step downstream of the wiring, which is
 * exactly the shape of test that let the whole `TABLE_STATUS` path go unsent for years.
 */
public final class TruncatingPullPlugin implements DataSourcePlugin {

    static final String PLUGIN_ID = "test.truncating-pull";
    static final String TABLE_ID = "cut";
    static final String SOURCE_ID = "cut-src";
    /** Flipped by a test between materialisations; read on the next snapshot. */
    static final AtomicBoolean TRUNCATE = new AtomicBoolean(true);
    /** Reads asked for — how a test tells a refresh that hit the SOURCE from one that did not. */
    static final java.util.concurrent.atomic.AtomicInteger SNAPSHOTS =
            new java.util.concurrent.atomic.AtomicInteger();
    /**
     * Non-null holds every read open until it is counted down.
     *
     * <p>The seam a test needs to look at a scope that is OPEN and UNREAD (ADR-0035 slice 5c-i).
     * Without it that window is whatever the scheduler leaves between registering the scope and the
     * first answer landing, which is not a window a test can stand in.
     */
    static volatile java.util.concurrent.CountDownLatch hold;
    /**
     * Reads ENTERED, per scope — which is what a test that waits for "this scope has been read"
     * actually needs.
     *
     * <p>{@link #SNAPSHOTS} is JVM-wide and so is this plugin: `@DirtiesContext(BEFORE_CLASS)` does
     * not close a class's context when the class ENDS, so a previous class's cadence keeps ticking
     * reads for ITS scope while the next class runs. A wait on the global counter is satisfied by
     * that foreign read in milliseconds, and the test proceeds against a scope that has not opened
     * yet. Keyed by the scope's own param, the two cannot be confused.
     */
    static final java.util.concurrent.ConcurrentHashMap<String, Integer> ENTERED =
            new java.util.concurrent.ConcurrentHashMap<>();

    public TruncatingPullPlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("id"), Set.of());
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        SNAPSHOTS.incrementAndGet();
        // Decided on ENTRY, before any blocking, as a real source does: the answer describes what it
        // read. The SCOPE is read here too — it is not blocking, and both counters have to move when
        // the read STARTS, so a test can tell that THIS scope's read is in flight while its state is
        // still UNREAD.
        final boolean cut = TRUNCATE.get();
        // Rows for the SCOPE that was asked for. A source that answers with rows outside it is not
        // just unhelpful: every scope of a table shares one keyed store, so the subscription's own
        // membership predicate drops them and the panel shows nothing (ADR-0035 §3).
        final String id = request.params().has("id") ? request.params().getString("id") : "a";
        ENTERED.merge(id, 1, Integer::sum);
        final java.util.concurrent.CountDownLatch held = hold;
        if (held != null) {
            try {
                held.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        final Iterator<Map.Entry<RecordKey, FieldMap>> rows = List.of(
                Map.entry(RecordKey.of(id), FieldMap.builder().put("id", id).build())).iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return rows;
            }

            @Override
            public boolean truncated() {
                // Stably ordered, as §4 requires of anything that truncates: the same prefix each
                // time, so the diff does not churn a different arbitrary subset in and out.
                return cut;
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
