package com.soliscode.webui.datasource.spi;

import java.time.Duration;

/**
 * The only way a plugin runs work (plugin-spi.md §threading contract). Host-owned and
 * virtual-thread backed, instrumented, and drained at {@code stop} — plugins never create raw
 * threads, executors, or timers. Tasks escaping with an exception are contained by the host.
 */
public interface Scheduler {

    /** Runs a task once, asynchronously. */
    void execute(Runnable task);

    /** Runs a task once after {@code delay}. */
    ScheduledHandle schedule(Runnable task, Duration delay);

    /** Runs a task repeatedly at a fixed rate; runs never overlap for a given handle. */
    ScheduledHandle scheduleAtFixedRate(Runnable task, Duration initialDelay, Duration period);
}
