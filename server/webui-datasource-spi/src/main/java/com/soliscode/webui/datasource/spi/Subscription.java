package com.soliscode.webui.datasource.spi;

/** Handle for an active SUBSCRIBE stream; {@link #close()} stops delivery and releases resources. */
public interface Subscription extends AutoCloseable {

    /**
     * Stops delivery and releases resources. Idempotent.
     *
     * <p>Like {@link DataSourcePlugin#stop()}, close() cancels future work and ceases delivery promptly
     * but need not be synchronous with an <em>already in-flight</em> callback — a run that has begun may
     * complete after close() returns ({@link ScheduledHandle#cancel()}). A caller needing a strict cutoff
     * must fence the listener.
     */
    @Override
    void close();
}
