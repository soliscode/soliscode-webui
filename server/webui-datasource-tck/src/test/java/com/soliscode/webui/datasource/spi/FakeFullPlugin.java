/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A conformant plugin exercising the full SPI — SUBSCRIBE + {@code snapshot} + QUERY + COMMAND — used to
 * prove the {@link com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck TCK}'s snapshot,
 * query, and command suites pass against a well-behaved plugin. It keeps a backing state map updated
 * <em>before</em> each delivery, so {@code snapshot()} satisfies read-your-own-emits.
 */
public final class FakeFullPlugin implements DataSourcePlugin {

    private static final TableSchema QUERY_SCHEMA = TableSchema.of(
            TableSchema.column("symbol", FieldType.STRING), TableSchema.column("v", FieldType.INT64));

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<ScheduledHandle> active = ConcurrentHashMap.newKeySet();
    private final Map<RecordKey, FieldMap> state = new ConcurrentHashMap<>();
    private PluginContext ctx;
    private int count;

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("test.fake-full", Version.of(0, 1, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE, Capability.QUERY, Capability.COMMAND));
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.count = context.config().getInt("count", 5);
    }

    @Override
    public void start() {
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        active.forEach(ScheduledHandle::cancel);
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
        final ScheduledHandle handle = ctx.scheduler().scheduleAtFixedRate(() -> {
            if (seeded.compareAndSet(false, true)) {
                for (int i = 0; i < count; i++) {
                    final RecordKey key = RecordKey.of("SYM" + i);
                    final FieldMap row = FieldMap.builder().string("symbol", "SYM" + i).int64("v", i).build();
                    state.put(key, row);            // update backing state before delivering (read-your-own-emits)
                    listener.onRecord(key, row);
                }
            } else {
                final int i = cursor.getAndUpdate(c -> (c + 1) % Math.max(1, count));
                final RecordKey key = RecordKey.of("SYM" + i);
                final FieldMap patch = FieldMap.builder().int64("v", i + 100L).build();
                state.put(key, FieldMap.builder().string("symbol", "SYM" + i).int64("v", i + 100L).build());
                listener.onPatch(key, patch);
            }
        }, Duration.ZERO, Duration.ofMillis(20));
        active.add(handle);
        return () -> {
            handle.cancel();
            active.remove(handle);
        };
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        boolean truncated = false;
        for (final Map.Entry<RecordKey, FieldMap> entry : new LinkedHashMap<>(state).entrySet()) {
            if (request.filter().isPresent() && !request.filter().get().evaluate(entry.getValue())) {
                continue;
            }
            if (rows.size() >= request.maxRows()) {
                truncated = true;
                break;
            }
            rows.add(Map.entry(entry.getKey(), entry.getValue()));
        }
        final boolean wasTruncated = truncated;
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return rows.iterator();
            }

            @Override
            public boolean truncated() {
                return wasTruncated;
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public QueryCursor query(final QuerySpec spec) {
        final List<FieldMap> all = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            all.add(FieldMap.builder().string("symbol", "Q" + i).int64("v", i).build());
        }
        final AtomicBoolean cancelled = new AtomicBoolean();   // cancel()/close() may run on any thread
        return new QueryCursor() {
            private int pos;

            @Override
            public TableSchema schema() {
                return QUERY_SCHEMA;
            }

            @Override
            public List<FieldMap> nextPage() {
                if (cancelled.get() || pos >= all.size()) {
                    return List.of();
                }
                final int end = Math.min(pos + spec.pageSize(), all.size());
                final List<FieldMap> page = List.copyOf(all.subList(pos, end));
                pos = end;
                return page;
            }

            @Override
            public void cancel() {
                cancelled.set(true);
            }

            @Override
            public void close() {
                cancel();
            }
        };
    }

    @Override
    public void execute(final CommandRequest command, final CommandCallback callback) {
        callback.ack();
        callback.result(FieldMap.builder().string("status", "ok").string("routeId", command.routeId().toString())
                .build());
    }
}
