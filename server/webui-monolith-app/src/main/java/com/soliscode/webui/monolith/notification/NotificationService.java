package com.soliscode.webui.monolith.notification;

/**
 * Produces and delivers server-originated notifications to entitled sessions (notification-service.md).
 * Fan-out is entitlement- and app-aware and ORDERED per session (notifications are a non-conflatable
 * class). Persistent history / {@code recent()} backfill is a later phase.
 */
public interface NotificationService {

    /** Resolve {@code event}'s audience against connected sessions and deliver it (ordered per session). */
    void raise(NotificationEvent event);

    /** Release a session's delivery mailbox when it disconnects. */
    void forget(String sessionId);
}
