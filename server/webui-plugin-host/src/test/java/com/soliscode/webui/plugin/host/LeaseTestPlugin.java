/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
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
 * A healthy SUBSCRIBE plugin for the adapter kill-over test that emits one record as soon as it is
 * subscribed, so each active instance pushes data onto the bus — letting the test observe data resume
 * after a failover, not just status. Each emission carries a globally-unique value so the test can tell a
 * fresh active instance's record from the previous one. Public no-arg ctor for the host's reflective
 * {@code newInstance}.
 */
public final class LeaseTestPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.lease";

    private static final AtomicLong EMISSIONS = new AtomicLong();

    public LeaseTestPlugin() {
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
        // Emit immediately so the active member always has data on the bus; the value is unique per emission.
        listener.onRecord(RecordKey.of("k"),
                FieldMap.builder().int64("v", EMISSIONS.incrementAndGet()).build());
        return () -> { };
    }
}
