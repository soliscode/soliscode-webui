/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Set;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A plugin written AFTER ADR-0035: it overrides the scoped {@code subscribe} rather than inheriting
 * the delegating default.
 *
 * <p>Its whole purpose is to be the other side of {@link HealthyTestPlugin} in
 * {@link ScopedSourceRefusalTest}. The two differ in exactly one respect — whether the scoped
 * overload is overridden — which is the difference the host's refusal is looking for, and a
 * difference no descriptor can report.
 *
 * <p>Public with a public no-arg constructor so the host's reflective {@code newInstance} (in another
 * package) can build it.
 */
public final class ScopedTestPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = HealthyTestPlugin.PLUGIN_ID;

    public ScopedTestPlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE));
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        return () -> { };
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
