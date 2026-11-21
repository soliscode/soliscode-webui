/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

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
 * A pull source that REFUSES one scope — the fixture the §6 refusal seam needs (ADR-0035 slice 8).
 *
 * <p>The real refuser is {@code FilesystemPlugin}, and it cannot be the fixture here: its root comes
 * from {@code ${WEBUI_FS_ROOT}} resolved against the process environment, which a {@code @SpringBootTest}
 * cannot set, so the bundled filesystem source does not start in this harness at all. Standing up a
 * source that refuses on a value instead keeps the assertions about the SEAM — which is what this
 * module owns — while the confinement itself is pinned where it lives, in the plugin's own module.
 *
 * <p>Deliberately a REAL plugin reached through the REAL host, for the reason the truncating fixture
 * beside it gives: a hand-made answer injected into the session starts one step downstream of the
 * wiring and cannot see it break.
 */
public final class RefusingPullPlugin implements DataSourcePlugin {

    static final String PLUGIN_ID = "test.refusing-pull";
    static final String SOURCE_ID = "refusing-src";
    /** Scoped and readable — the ordinary case. */
    static final String TABLE_ID = "refusable";
    /** Unscoped, same source: nothing to ask about, so it must not be asked. */
    static final String PLAIN_TABLE_ID = "refusable-plain";
    /** Scoped and role-gated, so a refusal about it must not name it. */
    static final String SECRET_TABLE_ID = "refusable-secret";

    /** The one param value this source will not serve. */
    static final String FORBIDDEN = "forbidden";
    /** The reason it gives — one constant, as the SPI requires of anything client-visible. */
    static final String REASON = "'id' is not one this source can read";

    /** Every ask that reached this plugin, so "was it asked at all" is assertable. */
    static final AtomicInteger ASKED = new AtomicInteger();

    public RefusingPullPlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 4, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("id"), Set.of());
    }

    @Override
    public Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        ASKED.incrementAndGet();
        final String id = params.has("id") ? params.getString("id") : null;
        return FORBIDDEN.equals(id) ? Optional.of(REASON) : Optional.empty();
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final String id = request.params().has("id") ? request.params().getString("id") : "any";
        // The confinement is still on the READ path, exactly as the SPI says: `refuseScope` being
        // advisory means this must refuse too, or the fixture would model a source that trusts it.
        if (FORBIDDEN.equals(id)) {
            throw new IllegalArgumentException("refusing to read " + id);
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
