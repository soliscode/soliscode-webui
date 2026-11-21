/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import com.soliscode.webui.conflation.ConflationScheduler;

/**
 * The checks that turn a lock-order violation in {@link ResumableSession} into an exception at the
 * moment it is made, naming the rule it broke.
 *
 * <p>Checked rather than documented because the violation is a deadlock, and a deadlock is the one
 * failure that leaves nothing to read: two threads, no exception, no log line, a session that simply
 * stops. The whole order is written out as edges in session-manager.md §Lock order (#245); each check
 * here guards one edge of it that has been broken before.
 */
final class SessionLockOrder {

    private SessionLockOrder() {
    }

    /**
     * {@code subsLock} is taken BEFORE {@code sendLock}, never after. It was broken once already,
     * inside the fix for the routing race that introduced {@code subsLock}: a status task holding
     * {@code subsLock} and waiting for {@code sendLock}, against a resume holding {@code sendLock} and
     * waiting for {@code subsLock}.
     */
    static void requireSubsBeforeSend(final Object sendLock, final Object subsLock, final String sessionId) {
        // Already holding it is not an inversion: the order was respected when it was first taken,
        // and a monitor is reentrant. Only taking it FRESH under `sendLock` is the cycle.
        if (Thread.holdsLock(sendLock) && !Thread.holdsLock(subsLock)) {
            throw new IllegalStateException(
                    "lock order: subsLock must be taken before sendLock (session " + sessionId + ")");
        }
    }

    /**
     * The conflation flush lock is taken BEFORE {@code sendLock} by anything that drops a
     * subscription while holding {@code sendLock}. {@code deregister} waits out an in-flight flush,
     * and a flush waits for {@code sendLock} to send — with only two threads, that was a resume dropping
     * the very subscription the flush timer was delivering (#245).
     */
    static void requireFlushBeforeSendToDrop(final Object sendLock, final ConflationScheduler conflation,
            final String sessionId) {
        if (Thread.holdsLock(sendLock) && !conflation.flushesHeldByCurrentThread()) {
            throw new IllegalStateException("lock order: the flush lock must be taken before sendLock"
                    + " to drop a subscription (session " + sessionId + ")");
        }
    }

    /**
     * Nothing takes {@code lifecycleLock} inside a socket write. {@code lifecycleLock} is ordered
     * before {@code sendLock}, and a failed write closes the socket ON THE WRITING THREAD — Tomcat's
     * blocking send runs {@code @OnClose} inline on a timeout, an interrupt or an I/O error — so a
     * detach reached from there must be deferred ({@code SessionManager.detach} does), never run (#245).
     */
    static void requireNotWriting(final Object sendLock, final String sessionId) {
        if (Thread.holdsLock(sendLock)) {
            throw new IllegalStateException(
                    "lock order: detach inside a socket write (session " + sessionId + "); defer it");
        }
    }
}
