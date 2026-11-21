/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A test plugin with one hot-patchable config key ({@code rate}) that records reconfigure calls — so a
 * reconcile test can distinguish an in-place hot-patch (the same instance, an incremented reconfigure
 * count, the new value applied) from a restart (a fresh instance, reconfigure count 0). Public + no-arg so
 * the host's reflective {@code newInstance} can build it.
 */
public final class ReconfigurableTestPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.reconfigurable";

    /** Sentinel rate value that makes {@link #reconfigure} throw — to exercise the host's failed-patch path. */
    public static final String EXPLODE = "explode";
    /** Sentinel rate value that makes {@link #reconfigure} block until {@link #releaseWedge} — a hung patch. */
    public static final String WEDGE = "wedge";

    private static volatile CountDownLatch wedgeGate = new CountDownLatch(0);

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("new"));
    private volatile String rate = "";
    private volatile int reconfigureCount;

    public ReconfigurableTestPlugin() {
    }

    /** Arm the wedge so the next {@code reconfigure(rate=WEDGE)} blocks until {@link #releaseWedge}. */
    static void armWedge() {
        wedgeGate = new CountDownLatch(1);
    }

    /** Release a wedged {@code reconfigure} so it returns. */
    static void releaseWedge() {
        wedgeGate.countDown();
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 2, 0),
                Set.of(Capability.SUBSCRIBE), Set.of("rate"));
    }

    @Override
    public void init(final PluginContext ctx) {
        this.rate = ctx.config().getString("rate", "");
    }

    @Override
    public void start() {
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    @Override
    public void reconfigure(final Config newConfig) {
        final String next = newConfig.getString("rate", rate);
        if (EXPLODE.equals(next)) {
            throw new IllegalStateException("induced reconfigure failure");
        }
        if (WEDGE.equals(next)) {
            // Block uninterruptibly (a contract-violating hung patch): a shutdownNow() interrupt from the
            // abandoning reconcile must not release us — only the test's releaseWedge().
            boolean interrupted = false;
            while (wedgeGate.getCount() > 0) {
                try {
                    wedgeGate.await();
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        this.rate = next;
        this.reconfigureCount++;
    }

    /** The current value of the patchable {@code rate} key (from init or the last reconfigure). */
    public String rate() {
        return rate;
    }

    /** How many times {@link #reconfigure} ran on this instance (0 ⇒ never hot-patched, e.g. after restart). */
    public int reconfigureCount() {
        return reconfigureCount;
    }
}
