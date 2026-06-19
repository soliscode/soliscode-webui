package com.soliscode.webui.monolith.notification;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Default fan-out: resolves an event's audience against the {@link SessionRegistry} (app- and
 * entitlement-scoped) and enqueues delivery to each matching session's ordered {@link SessionMailbox}.
 * Per-session mailboxes give ORDERED delivery without head-of-line blocking across sessions; a mailbox
 * is created on first delivery and dropped on {@link #forget}. Default home is the monolith; the ports
 * keep it ready to move to a dedicated session module.
 */
public final class DefaultNotificationService implements NotificationService {

    /** Default per-session mailbox depth before overflow (counted) — notifications are low-rate. */
    public static final int DEFAULT_MAILBOX_CAPACITY = 256;

    private final SessionRegistry registry;
    private final Executor executor;
    private final int mailboxCapacity;
    private final Map<String, SessionMailbox> mailboxes = new ConcurrentHashMap<>();
    private final AtomicLong dropped = new AtomicLong();

    public DefaultNotificationService(final SessionRegistry sessionRegistry, final Executor deliveryExecutor) {
        this(sessionRegistry, deliveryExecutor, DEFAULT_MAILBOX_CAPACITY);
    }

    public DefaultNotificationService(final SessionRegistry sessionRegistry, final Executor deliveryExecutor,
            final int capacity) {
        this.registry = sessionRegistry;
        this.executor = deliveryExecutor;
        this.mailboxCapacity = capacity;
    }

    @Override
    public void raise(final NotificationEvent event) {
        for (final SessionView session : registry.sessions()) {
            if (session.active() && session.appId().equals(event.appId()) && matches(event.audience(), session)) {
                mailbox(session.sessionId()).enqueue(() -> session.deliver(event));
            }
        }
    }

    @Override
    public void forget(final String sessionId) {
        mailboxes.remove(sessionId);
    }

    /** Notifications dropped due to a full per-session mailbox (observable loss). */
    public long droppedCount() {
        return dropped.get();
    }

    private SessionMailbox mailbox(final String sessionId) {
        return mailboxes.computeIfAbsent(sessionId, id -> new SessionMailbox(executor, mailboxCapacity, dropped));
    }

    private static boolean matches(final Audience audience, final SessionView session) {
        return switch (audience) {
            case Audience.All _ -> true;
            case Audience.Roles roles -> !Collections.disjoint(roles.roles(), session.roles());
            case Audience.Users users -> users.userIds().contains(session.subject());
            case Audience.Session target -> target.sessionId().equals(session.sessionId());
        };
    }
}
