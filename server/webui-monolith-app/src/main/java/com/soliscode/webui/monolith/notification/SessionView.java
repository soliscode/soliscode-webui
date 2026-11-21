/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.util.Set;

/**
 * The fan-out's view of a connected session (the monolith adapts {@code ResumableSession} to this; tests
 * use a fake). Decouples the {@link NotificationService} from the session implementation so it can move
 * to a dedicated module later. {@link #deliver} is invoked on the session's mailbox thread, in order.
 */
public interface SessionView {

    /**
     * The session's id, which {@link Audience.Session} addresses.
     *
     * @return the session id
     */
    String sessionId();

    /**
     * The authenticated subject, which {@link Audience.Users} matches.
     *
     * @return the session's subject
     */
    String subject();

    /**
     * The session's entitlements snapshot, which {@link Audience.Roles} intersects.
     *
     * @return the session's roles
     */
    Set<String> roles();

    /**
     * The application the session belongs to; an event is delivered only to sessions of its app.
     *
     * @return the session's app id
     */
    String appId();

    /**
     * Whether the session is attached and can receive a push now (detached sessions are skipped).
     *
     * @return true if the session is attached
     */
    boolean active();

    /**
     * Encode + send the notification to this session. Called serially per session (ordered).
     *
     * @param event the notification to send
     */
    void deliver(NotificationEvent event);

    /**
     * Tell this session its mailbox lost {@code droppedCount} deliveries so far (#51): sent out-of-band
     * (never through the droppable mailbox), on the delivery executor. The implementation owns the
     * compatibility gate — a session that negotiated {@code < 1.15} must never receive the push.
     *
     * @param droppedCount the deliveries the session's mailbox has dropped so far
     */
    void notifyGap(long droppedCount);
}
