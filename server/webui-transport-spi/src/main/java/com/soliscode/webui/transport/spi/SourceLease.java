/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
     *
     * @return {@code true} iff this member holds the lease after the call
     */
    boolean tryAcquireOrRenew();

    /**
     * Whether this member holds the lease as of the last {@link #tryAcquireOrRenew()}.
     *
     * @return {@code true} if this member held the lease after the last heartbeat
     */
    boolean isHeld();

    /**
     * The fencing token of the current holding (monotonically increasing per acquisition); 0 if never held.
     *
     * @return the current holding's lease epoch, or {@code 0} if this member has never held the lease
     */
    long epoch();

    /** Release the lease if held (graceful step-down), letting a standby acquire immediately. Idempotent. */
    @Override
    void close();
}
