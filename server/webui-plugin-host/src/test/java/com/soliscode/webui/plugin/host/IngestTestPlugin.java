/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A healthy SUBSCRIBE plugin for the end-to-end {@link PluginHostTest}: it records the listener bound by
 * each {@code subscribe} so the test can push records through it. The host builds instances reflectively
 * (in another package), so the most-recently-constructed instance is published to a static
 * {@link #latest()} for the test to reach. Public with a public no-arg constructor for the host's
 * reflective {@code newInstance}.
 */
public final class IngestTestPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.ingest";

    private static volatile IngestTestPlugin latest;

    private final Map<String, SubscriptionListener> listeners = new ConcurrentHashMap<>();
    private final BlockingQueue<String> subscribeEvents = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> closeEvents = new LinkedBlockingQueue<>();

    public IngestTestPlugin() {
        latest = this;
    }

    /** Forget the most-recent instance — call before a scenario so {@link #latest()} is unambiguous. */
    static void reset() {
        latest = null;
    }

    /** The most-recently-constructed instance (the one the host activated for a single healthy source). */
    static IngestTestPlugin latest() {
        return latest;
    }

    SubscriptionListener listenerFor(final String tableId) {
        return listeners.get(tableId);
    }

    /** Block until the next {@code subscribe}, returning its tableId (or null on timeout). */
    String awaitSubscribe(final long timeout, final TimeUnit unit) throws InterruptedException {
        return subscribeEvents.poll(timeout, unit);
    }

    /** Block until the next subscription {@code close}, returning its tableId (or null on timeout). */
    String awaitClose(final long timeout, final TimeUnit unit) throws InterruptedException {
        return closeEvents.poll(timeout, unit);
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE));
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

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        listeners.put(table.tableId(), listener);
        subscribeEvents.add(table.tableId());
        return () -> {
            listeners.remove(table.tableId());
            closeEvents.add(table.tableId());
        };
    }
}
