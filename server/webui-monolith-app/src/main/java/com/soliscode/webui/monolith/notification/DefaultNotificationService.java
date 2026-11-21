/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default fan-out: resolves an event's audience against the {@link SessionRegistry} (app- and
 * entitlement-scoped) and enqueues delivery to each matching session's ordered {@link SessionMailbox}.
 * Per-session mailboxes give ORDERED delivery without head-of-line blocking across sessions; a mailbox
 * is created on first delivery and dropped on {@link #forget}. Non-session-audience events are archived
 * to the {@link NotificationHistory} port before fan-out (#51) — session-audience events are ephemera
 * and never persisted. Default home is the monolith; the ports keep it ready to move to a dedicated
 * session module.
 */
public final class DefaultNotificationService implements NotificationService {

    /** Default per-session mailbox depth before overflow (counted) — notifications are low-rate. */
    public static final int DEFAULT_MAILBOX_CAPACITY = 256;

    private static final Logger LOG = LoggerFactory.getLogger(DefaultNotificationService.class);

    private final SessionRegistry registry;
    private final Executor executor;
    private final int mailboxCapacity;
    private final NotificationHistory history;
    private final Map<String, SessionMailbox> mailboxes = new ConcurrentHashMap<>();
    private final AtomicLong dropped = new AtomicLong();

    /**
     * A service with the default mailbox depth and no history.
     *
     * @param sessionRegistry  the connected sessions audiences are resolved against
     * @param deliveryExecutor runs each session's mailbox and the out-of-band gap signals
     */
    public DefaultNotificationService(final SessionRegistry sessionRegistry, final Executor deliveryExecutor) {
        this(sessionRegistry, deliveryExecutor, DEFAULT_MAILBOX_CAPACITY, NotificationHistory.NOOP);
    }

    /**
     * A service with no history.
     *
     * @param sessionRegistry  the connected sessions audiences are resolved against
     * @param deliveryExecutor runs each session's mailbox and the out-of-band gap signals
     * @param capacity         per-session mailbox depth; a delivery past it is dropped and counted
     */
    public DefaultNotificationService(final SessionRegistry sessionRegistry, final Executor deliveryExecutor,
            final int capacity) {
        this(sessionRegistry, deliveryExecutor, capacity, NotificationHistory.NOOP);
    }

    /**
     * A service archiving non-session-audience events to {@code historyPort}.
     *
     * @param sessionRegistry  the connected sessions audiences are resolved against
     * @param deliveryExecutor runs each session's mailbox and the out-of-band gap signals
     * @param capacity         per-session mailbox depth; a delivery past it is dropped and counted
     * @param historyPort      where non-session-audience events are archived, and {@link #recent} reads
     */
    public DefaultNotificationService(final SessionRegistry sessionRegistry, final Executor deliveryExecutor,
            final int capacity, final NotificationHistory historyPort) {
        this.registry = sessionRegistry;
        this.executor = deliveryExecutor;
        this.mailboxCapacity = capacity;
        this.history = historyPort;
    }

    @Override
    public void raise(final NotificationEvent event) {
        if (!(event.audience() instanceof Audience.Session)) {
            history.persist(event); // async + bounded behind the port; Session audiences are ephemeral
        }
        final Set<String> live = new HashSet<>();
        for (final SessionView session : registry.sessions()) {
            live.add(session.sessionId());
            if (session.active() && session.appId().equals(event.appId()) && matches(event.audience(), session)) {
                mailbox(session.sessionId()).enqueue(() -> session.deliver(event));
            }
        }
        // Self-healing backstop: drop mailboxes for sessions no longer connected, in case a terminal
        // removal skipped forget() or a forget()/enqueue race recreated one for a since-closed session.
        mailboxes.keySet().removeIf(id -> !live.contains(id));
    }

    @Override
    public List<NotificationEvent> recent(final String userId, final Set<String> roles, final String appId,
            final int limit) {
        return history.recent(userId, roles, appId, limit);
    }

    @Override
    public void healServed(final String sessionId) {
        final SessionMailbox mailbox = mailboxes.get(sessionId);
        if (mailbox != null) {
            mailbox.rearm(); // the heal consumed the signal: a later drop starts a new episode
        }
    }

    @Override
    public void forget(final String sessionId) {
        mailboxes.remove(sessionId);
    }

    /** Number of live per-session mailboxes (test seam for the prune/forget lifecycle). */
    int mailboxCount() {
        return mailboxes.size();
    }

    /**
     * Notifications dropped due to a full per-session mailbox (observable loss).
     *
     * @return the drops across all sessions since this service was built
     */
    public long droppedCount() {
        return dropped.get();
    }

    private SessionMailbox mailbox(final String sessionId) {
        return mailboxes.computeIfAbsent(sessionId,
                id -> new SessionMailbox(executor, mailboxCapacity, dropped, count -> dispatchGap(id, count)));
    }

    /**
     * Sends the gap signal out-of-band (#51): as its own task on the delivery executor — never inline on
     * the producer's raise() thread (the socket write is synchronous) and never through the droppable
     * mailbox. The session is re-resolved at dispatch time so a since-closed session is simply skipped;
     * the view owns the version gate.
     */
    private void dispatchGap(final String sessionId, final long droppedCount) {
        executor.execute(() -> {
            for (final SessionView session : registry.sessions()) {
                if (session.sessionId().equals(sessionId)) {
                    try {
                        session.notifyGap(droppedCount);
                    } catch (final RuntimeException e) {
                        LOG.warn("NOTIFICATION_GAP send failed: session={}", sessionId, e);
                    }
                    return;
                }
            }
        });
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
