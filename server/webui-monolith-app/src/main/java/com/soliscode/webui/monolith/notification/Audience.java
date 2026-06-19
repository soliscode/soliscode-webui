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

    /** Sessions whose role set intersects {@code roles}. */
    record Roles(Set<String> roles) implements Audience {
    }

    /** Sessions whose subject is in {@code userIds}. */
    record Users(Set<String> userIds) implements Audience {
    }

    /** A single session by id. */
    record Session(String sessionId) implements Audience {
    }

    static Audience all() {
        return new All();
    }

    static Audience roles(final Set<String> roles) {
        return new Roles(Set.copyOf(roles));
    }

    static Audience users(final Set<String> userIds) {
        return new Users(Set.copyOf(userIds));
    }

    static Audience session(final String sessionId) {
        return new Session(sessionId);
    }
}
