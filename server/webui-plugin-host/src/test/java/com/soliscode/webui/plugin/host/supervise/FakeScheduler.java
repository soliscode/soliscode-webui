/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import java.time.Duration;
import java.util.function.BooleanSupplier;

import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;

/**
 * Deterministic {@link Scheduler} test double: captures the periodic health-poll task and the one-shot
 * restart task so a test can fire them on demand, and runs {@code execute} (the bounded {@code stop})
 * inline — or drops it, to simulate a hung stop that the supervisor must abandon at its deadline.
 */
final class FakeScheduler implements Scheduler {

    private Runnable poll;
    private boolean pollCancelled;
    private Runnable once;
    private boolean onceCancelled;
    private boolean executeInline = true;

    @Override
    public void execute(final Runnable task) {
        if (executeInline) {
            task.run();
        }
        // else: dropped — the stop never completes, exercising the supervisor's stop-deadline path.
    }

    @Override
    public ScheduledHandle schedule(final Runnable task, final Duration delay) {
        this.once = task;
        this.onceCancelled = false;
        return new Handle(() -> onceCancelled = true, () -> onceCancelled);
    }

    @Override
    public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
            final Duration period) {
        this.poll = task;
        this.pollCancelled = false;
        return new Handle(() -> pollCancelled = true, () -> pollCancelled);
    }

    boolean polling() {
        return poll != null && !pollCancelled;
    }

    void firePoll() {
        if (polling()) {
            poll.run();
        }
    }

    void fireScheduled() {
        if (once != null && !onceCancelled) {
            once.run();
        }
    }

    void dropStopTasks() {
        this.executeInline = false;
    }

    private static final class Handle implements ScheduledHandle {
        private final Runnable onCancel;
        private final BooleanSupplier cancelled;

        Handle(final Runnable cancelAction, final BooleanSupplier cancelledCheck) {
            this.onCancel = cancelAction;
            this.cancelled = cancelledCheck;
        }

        @Override
        public void cancel() {
            onCancel.run();
        }

        @Override
        public boolean isCancelled() {
            return cancelled.getAsBoolean();
        }
    }
}
