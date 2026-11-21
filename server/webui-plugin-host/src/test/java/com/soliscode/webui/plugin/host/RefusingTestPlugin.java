/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A plugin that OVERRIDES {@code refuseScope}, so the host has a reason to ask it (ADR-0035 slice 8).
 *
 * <p>Every way of answering is switchable from a static, because the host's whole contract here is
 * about the ways of NOT getting an answer — a throw, a hang, a refusal, silence — and they have to be
 * exercised against one plugin or the test would be comparing four different sources instead of four
 * behaviours.
 *
 * <p>Public with a public no-arg constructor so the host's reflective {@code newInstance} can build it.
 */
public final class RefusingTestPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.refusing";

    /** How the next {@code refuseScope} answers. */
    public enum Answer {
        SILENT, REFUSE, THROW, NULL,
        /** Blocks, and an interrupt unblocks it — so the host's cancel returns its permit at once. */
        HANG,
        /**
         * Blocks, and an interrupt does NOT unblock it.
         *
         * <p>This is the case the host's permit pool exists for, and the one {@link #HANG} cannot
         * model: a {@code toRealPath} on a stale mount ignores interruption, so the task outlives the
         * deadline that abandoned it and keeps its permit until the mount answers. A fixture that
         * merely sleeps returns its permit the moment the host cancels, and a pool bounded against it
         * can never be seen to fill.
         */
        WEDGE
    }

    /** Counts every ask that reached this plugin. */
    public static final AtomicInteger ASKED = new AtomicInteger();

    static volatile Answer answer = Answer.SILENT;
    /** The reason returned for {@link Answer#REFUSE}; long values exercise the host's truncation. */
    static volatile String reason = "no";
    /** Released when a HANGing ask may return, so a test never leaks a wedged thread. */
    static volatile CountDownLatch released = new CountDownLatch(1);
    /** Non-null holds {@code start()}, so a test can look at a source that is registered and not live. */
    static volatile CountDownLatch startGate;
    /** Counted down as {@code start()} is entered, so a test need not guess when that is. */
    static volatile CountDownLatch starting = new CountDownLatch(1);

    public RefusingTestPlugin() {
    }

    static void reset() {
        answer = Answer.SILENT;
        reason = "no";
        ASKED.set(0);
        released.countDown();
        released = new CountDownLatch(1);
        final CountDownLatch gate = startGate;
        if (gate != null) {
            gate.countDown();   // never leave a start blocked for the next class in this fork
        }
        startGate = null;
        starting = new CountDownLatch(1);
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 4, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
    }

    @Override
    public Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        ASKED.incrementAndGet();
        switch (answer) {
            case REFUSE:
                return Optional.of(reason);
            case THROW:
                throw new IllegalStateException("this plugin is broken");
            case NULL:
                return null;   // the one misbehaviour that is a VALUE rather than an exception
            case HANG:
                try {
                    // Waits to be RELEASED rather than sleeping a fixed time: the host is supposed to
                    // give up on this, and a test that slept would be racing its own timer.
                    released.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Optional.empty();
            case WEDGE:
                boolean freed = false;
                while (!freed) {
                    try {
                        released.await();
                        freed = true;
                    } catch (final InterruptedException swallowed) {
                        freed = false;   // an interrupt does not unblock a stale mount
                    }
                }
                return Optional.empty();
            default:
                return Optional.empty();
        }
    }

    @Override
    public void init(final PluginContext ctx) {
    }

    @Override
    public void start() {
        starting.countDown();
        final CountDownLatch gate = startGate;
        if (gate != null) {
            try {
                gate.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void stop() {
    }

    @Override
    public HealthStatus health() {
        return HealthStatus.up();
    }
}
