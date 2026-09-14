package com.soliscode.webui.datasource.spi;

/** Handle for an active SUBSCRIBE stream; {@link #close()} stops delivery and releases resources. */
public interface Subscription extends AutoCloseable {

    /**
     * Re-point this subscription at a new scope without tearing it down (ADR-0035 §2).
     *
     * <p>Optional. The default throws, and the host catches it and does close-then-reopen — which is
     * correct for any source and free for a stateless one. Implement it only where reopening costs
     * something worth avoiding, such as a connection or a login.
     *
     * <p>A re-point is <strong>not</strong> a refresh: the listener should see the new scope's rows
     * replace the old scope's, not merge with them. The host issues the clear; a plugin implementing
     * this need only begin producing the new scope.
     *
     * @param params the new scope's params
     * @throws UnsupportedOperationException if this source cannot re-point (the default)
     */
    default void repoint(final com.soliscode.webui.common.field.FieldMap params) {
        throw new UnsupportedOperationException("this subscription cannot be re-pointed");
    }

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
