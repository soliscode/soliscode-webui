package com.soliscode.webui.transport.spi;

/**
 * A single-active-member lease for a singleton source within an adapter group (plugin-host.md
 * §adapterGroup). One member runs the source; the others stand by with the plugin instantiated but not
 * started, and one takes over when the holder's lease lapses. The host drives the lease by calling
 * {@link #tryAcquireOrRenew()} on a heartbeat faster than the lease TTL.
 *
 * <p>{@link #epoch()} is the fencing token: it increases on each fresh acquisition (a new holding
 * tenure), so records published under an older epoch can be discarded after a takeover — a zombie
 * holder that resumes after losing the lease can't corrupt the new holder's stream.
 */
public interface SourceLease extends AutoCloseable {

    /**
     * Heartbeat: acquire the lease if it is free or expired, renew it if this member already holds it, or
     * observe another member's holding. Returns {@code true} iff this member holds the lease afterwards.
     */
    boolean tryAcquireOrRenew();

    /** Whether this member holds the lease as of the last {@link #tryAcquireOrRenew()}. */
    boolean isHeld();

    /** The fencing token of the current holding (monotonically increasing per acquisition); 0 if never held. */
    long epoch();

    /** Release the lease if held (graceful step-down), letting a standby acquire immediately. Idempotent. */
    @Override
    void close();
}
