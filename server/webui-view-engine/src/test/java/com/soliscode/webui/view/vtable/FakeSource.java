/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.soliscode.webui.common.record.RecordDelta;

/**
 * A {@link VirtualTable.SourceSubscriber} test double: records each table's delta consumers, lets a test
 * {@link #push} deltas to them, and tracks how many subscriptions are currently open (so teardown is
 * observable).
 */
final class FakeSource implements VirtualTable.SourceSubscriber {

    private final Map<String, List<Consumer<RecordDelta>>> consumers = new HashMap<>();
    private final AtomicInteger open = new AtomicInteger();

    @Override
    public AutoCloseable subscribe(final String tableId, final Consumer<RecordDelta> onDelta) {
        consumers.computeIfAbsent(tableId, t -> new ArrayList<>()).add(onDelta);
        open.incrementAndGet();
        return () -> {
            consumers.getOrDefault(tableId, new ArrayList<>()).remove(onDelta);
            open.decrementAndGet();
        };
    }

    void push(final String tableId, final RecordDelta delta) {
        consumers.getOrDefault(tableId, List.of()).forEach(consumer -> consumer.accept(delta));
    }

    int openSubscriptions() {
        return open.get();
    }
}
