package com.soliscode.webui.datasource.spi;

/** Handle to a task submitted to the {@link Scheduler}; cancel to stop future runs. */
public interface ScheduledHandle {

    /** Cancels future executions; in-flight runs complete. Idempotent. */
    void cancel();

    boolean isCancelled();
}
