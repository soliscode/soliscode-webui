/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A test plugin whose {@link #start()} blocks UNINTERRUPTIBLY on a shared gate until the test releases it —
 * simulating a plugin that violates the non-blocking-lifecycle contract and wedges past the host's
 * per-source reconcile deadline. Lets a reconcile test drive the hung-start fence: the reconcile times the
 * action out (the gate is closed), and when the test finally opens the gate the start returns and must tear
 * itself down for the abandoned generation. Static latches (reset per test) because the host builds the
 * instance reflectively via {@code newInstance}, so the test can't hold a reference before start.
 */
public final class BlockingStartTestPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.blocking-start";

    private static volatile CountDownLatch gate = new CountDownLatch(1);
    private static volatile CountDownLatch entered = new CountDownLatch(1);

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("new"));

    public BlockingStartTestPlugin() {
    }

    /** Reset the shared latches before a test drives a fresh hung-start scenario. */
    static void reset() {
        gate = new CountDownLatch(1);
        entered = new CountDownLatch(1);
    }

    /** Block until {@code start()} has been entered (so the test knows the action is mid-flight). */
    static void awaitEntered() throws InterruptedException {
        entered.await();
    }

    /** Unblock the wedged {@code start()} so it returns. */
    static void release() {
        gate.countDown();
    }

    static PluginDescriptor descriptorOf() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 2, 0),
                Set.of(Capability.SUBSCRIBE));
    }

    @Override
    public PluginDescriptor descriptor() {
        return descriptorOf();
    }

    @Override
    public void init(final PluginContext ctx) {
    }

    @Override
    public void start() {
        entered.countDown();
        // Wait uninterruptibly: a shutdownNow() interrupt from the abandoning reconcile must NOT release us
        // (that is what makes this a genuinely-wedged start rather than a clean cancellation).
        boolean interrupted = false;
        while (true) {
            try {
                gate.await();
                break;
            } catch (final InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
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
}
