/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.util.Set;

/**
 * Who a notification is delivered to (notification-service.md), resolved against connected sessions:
 * everyone, a role set (non-empty intersection with the session's entitlements, doc 09), a set of
 * subjects, or a single session. App scoping is applied separately by the service.
 */
public sealed interface Audience permits Audience.All, Audience.Roles, Audience.Users, Audience.Session {

    /** All entitled sessions of the app. */
    record All() implements Audience {
    }

    /**
     * Sessions whose role set intersects {@code roles}.
     *
     * @param roles the roles addressed; a session holding any one of them receives the notification
     */
    record Roles(Set<String> roles) implements Audience {
    }

    /**
     * Sessions whose subject is in {@code userIds}.
     *
     * @param userIds the subjects addressed, matched against each session's authenticated subject
     */
    record Users(Set<String> userIds) implements Audience {
    }

    /**
     * A single session by id. A session audience is ephemeral: it is never archived to the history.
     *
     * @param sessionId the id of the one session addressed
     */
    record Session(String sessionId) implements Audience {
    }

    /**
     * Every entitled session of the event's app.
     *
     * @return an {@link All} audience
     */
    static Audience all() {
        return new All();
    }

    /**
     * The sessions holding at least one of {@code roles}.
     *
     * @param roles the roles addressed; copied, so it must not be null or contain null
     * @return a {@link Roles} audience over an immutable copy of {@code roles}
     */
    static Audience roles(final Set<String> roles) {
        return new Roles(Set.copyOf(roles));
    }

    /**
     * The sessions whose subject is one of {@code userIds}.
     *
     * @param userIds the subjects addressed; copied, so it must not be null or contain null
     * @return a {@link Users} audience over an immutable copy of {@code userIds}
     */
    static Audience users(final Set<String> userIds) {
        return new Users(Set.copyOf(userIds));
    }

    /**
     * The one session with id {@code sessionId}.
     *
     * @param sessionId the id of the session addressed
     * @return a {@link Session} audience
     */
    static Audience session(final String sessionId) {
        return new Session(sessionId);
    }
}
