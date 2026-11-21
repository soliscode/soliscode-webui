/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Duration;

import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;

/**
 * A {@link Scheduler} test double that captures the single fixed-rate drain task so a test can fire it
 * deterministically with {@link #tick()} and observe cancellation.
 */
final class RecordingScheduler implements Scheduler {

    private Runnable periodicTask;
    private Duration period;
    private boolean cancelled;

    @Override
    public void execute(final Runnable task) {
        task.run();
    }

    @Override
    public ScheduledHandle schedule(final Runnable task, final Duration delay) {
        return handle();
    }

    @Override
    public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
            final Duration fixedPeriod) {
        this.periodicTask = task;
        this.period = fixedPeriod;
        return handle();
    }

    boolean hasPeriodicTask() {
        return periodicTask != null;
    }

    Duration period() {
        return period;
    }

    boolean cancelled() {
        return cancelled;
    }

    /** Run the captured drain task once, as a scheduler tick would (no-op if cancelled or none scheduled). */
    void tick() {
        if (periodicTask != null && !cancelled) {
            periodicTask.run();
        }
    }

    private ScheduledHandle handle() {
        return new ScheduledHandle() {
            @Override
            public void cancel() {
                cancelled = true;
            }

            @Override
            public boolean isCancelled() {
                return cancelled;
            }
        };
    }
}
