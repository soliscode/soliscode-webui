/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A scoped source whose params are not its columns, and whose stream uses every delivery kind — the
 * subject for the kit's scope check where {@link ScopedOnlyPlugin} cannot reach it.
 *
 * <p>The scope arrives by param ID ({@link #PARAM_VENUE_ID}, {@link #PARAM_TICK}, {@link #PARAM_REGION})
 * and rows carry it by COLUMN ({@code venue}, {@code tick}, {@code region}): the kit must re-key the scope
 * the way the host does — a declared param to its column, a param whose id is its column unchanged, an
 * undeclared one passed through — before it can compare a row. Each tick it emits, for one key: a patch
 * for a key nothing holds (which INSERTS, so carries the whole scope), the full row, a patch carrying only
 * what moved, and a delete; every fourth tick ends in a clear.
 */
public final class RekeyedScopePlugin implements DataSourcePlugin {

    /** The venue param's id; its column is {@code venue}. */
    public static final String PARAM_VENUE_ID = "venueId";

    /** A param whose id is its column. */
    public static final String PARAM_TICK = "tick";

    /** A param the table does not declare, which the kit passes through as a column of the same name. */
    public static final String PARAM_REGION = "region";

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<ScheduledHandle> active = ConcurrentHashMap.newKeySet();
    private PluginContext ctx;

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("test.rekeyed-scope", Version.of(0, 1, 0), Version.of(0, 5, 0),
                Set.of(Capability.SUBSCRIBE), Set.of(), null, Set.of(PARAM_VENUE_ID, PARAM_TICK, PARAM_REGION),
                Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
    }

    @Override
    public void start() {
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        for (final ScheduledHandle handle : active) {
            handle.cancel();
        }
        active.clear();
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        final String venue = request.params().getString(PARAM_VENUE_ID);
        final BigDecimal tick = request.params().getDecimal(PARAM_TICK);
        final String region = request.params().getString(PARAM_REGION);
        if (venue == null || tick == null || region == null) {
            throw new IllegalArgumentException("the TCK did not carry the scope by param id: " + request.params());
        }
        final AtomicInteger cursor = new AtomicInteger();
        final ScheduledHandle handle = ctx.scheduler().scheduleAtFixedRate(() -> {
            final int i = cursor.getAndUpdate(c -> (c + 1) % 4);
            final RecordKey key = RecordKey.of(venue + ":" + i);
            final FieldMap scoped = FieldMap.builder()
                    .string("venue", venue).decimal("tick", tick).string("region", region)
                    .string("id", String.valueOf(i))
                    .build();
            listener.onPatch(key, scoped.merge(FieldMap.builder().string("seq", "insert").build()));
            listener.onRecord(key, scoped);
            listener.onPatch(key, FieldMap.builder().string("seq", String.valueOf(i)).build());
            listener.onDelete(key);
            if (i == 3) {
                listener.onClear();
            }
        }, Duration.ZERO, Duration.ofMillis(5));
        active.add(handle);
        return () -> {
            handle.cancel();
            active.remove(handle);
        };
    }
}
