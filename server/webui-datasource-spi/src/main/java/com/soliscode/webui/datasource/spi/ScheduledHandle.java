package com.soliscode.webui.datasource.spi;

/** Handle to a task submitted to the {@link Scheduler}; cancel to stop future runs. */
public interface ScheduledHandle {

    /**
     * Cancels future executions; a run already in flight completes (cancel is non-interrupting).
     * Idempotent. This is why {@link DataSourcePlugin#stop()} / {@link Subscription#close()} cease
     * delivery promptly but not instantly — a strict cutoff requires fencing the listener, not cancel().
     */
    void cancel();

    boolean isCancelled();
}
