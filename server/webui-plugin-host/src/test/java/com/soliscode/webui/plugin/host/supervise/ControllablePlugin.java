/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

/** A {@link DataSourcePlugin} whose health and lifecycle the supervisor tests drive directly. */
final class ControllablePlugin implements DataSourcePlugin {

    private static final PluginDescriptor DESC = new PluginDescriptor(
            "ctrl", Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));

    final AtomicInteger inits = new AtomicInteger();
    final AtomicInteger starts = new AtomicInteger();
    final AtomicInteger stops = new AtomicInteger();

    private volatile HealthStatus health = HealthStatus.up();
    private volatile boolean failNextStart;
    private volatile Throwable healthError;

    @Override
    public PluginDescriptor descriptor() {
        return DESC;
    }

    @Override
    public void init(final PluginContext ctx) {
        inits.incrementAndGet();
    }

    @Override
    public void start() {
        if (failNextStart) {
            failNextStart = false;
            throw new IllegalStateException("induced start failure");
        }
        starts.incrementAndGet();
    }

    @Override
    public void stop() {
        stops.incrementAndGet();
    }

    @Override
    public HealthStatus health() {
        final Throwable err = healthError;
        if (err instanceof Error error) {
            throw error;
        }
        if (err instanceof RuntimeException runtime) {
            throw runtime;
        }
        return health;
    }

    void setHealth(final HealthStatus next) {
        this.health = next;
    }

    void failStartOnce() {
        this.failNextStart = true;
    }

    void throwOnHealth(final Throwable error) {
        this.healthError = error;
    }
}
