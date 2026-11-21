/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A minimal, conformant SUBSCRIBE plugin used to prove the {@link
 * com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck TCK} passes against a well-behaved
 * plugin and to exercise the reference context/scheduler. Emits {@code count} seed rows then patches
 * on a rotating key, all via the host scheduler so listener failures are contained.
 */
public final class FakeSubscribePlugin implements DataSourcePlugin {

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<ScheduledHandle> active = ConcurrentHashMap.newKeySet();
    private PluginContext ctx;
    private int count;
    private int ratePerSecond;

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("test.fake-subscribe",
                Version.of(0, 1, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.count = context.config().getInt("count", 3);
        this.ratePerSecond = context.config().getInt("ratePerSecond", 50);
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
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        final AtomicBoolean seeded = new AtomicBoolean();
        final AtomicReference<Integer> cursor = new AtomicReference<>(0);
        final Duration period = Duration.ofNanos(1_000_000_000L / Math.max(1, ratePerSecond));
        final ScheduledHandle handle = ctx.scheduler().scheduleAtFixedRate(() -> {
            if (seeded.compareAndSet(false, true)) {
                for (int i = 0; i < count; i++) {
                    listener.onRecord(RecordKey.of("SYM" + i),
                            FieldMap.builder().string("symbol", "SYM" + i).int64("v", i).build());
                }
            } else {
                final int i = cursor.getAndUpdate(c -> (c + 1) % Math.max(1, count));
                listener.onPatch(RecordKey.of("SYM" + i),
                        FieldMap.builder().int64("v", i + System.identityHashCode(listener)).build());
            }
        }, Duration.ZERO, period);
        active.add(handle);
        return () -> {
            handle.cancel();
            active.remove(handle);
        };
    }
}
