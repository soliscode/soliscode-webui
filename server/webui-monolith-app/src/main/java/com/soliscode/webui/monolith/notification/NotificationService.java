package com.soliscode.webui.monolith.notification;

import java.util.List;
import java.util.Set;

/**
 * Produces and delivers server-originated notifications to entitled sessions (notification-service.md).
 * Fan-out is entitlement- and app-aware and ORDERED per session (notifications are a non-conflatable
 * class). Non-session-audience events are also archived to a bounded history backing {@link #recent}
 * — the client's panel backfill on connect/reconnect and {@code NOTIFICATION_GAP} heal (#51).
 */
public interface NotificationService {

    /** Resolve {@code event}'s audience against connected sessions and deliver it (ordered per session). */
    void raise(NotificationEvent event);

    /**
     * The caller's recent notification history (panel backfill + gap healing, #51): newest first, at
     * most {@code limit}. {@code roles} is the session's entitlements snapshot — role-audience history
     * matches against it at read time.
     */
    List<NotificationEvent> recent(String userId, Set<String> roles, String appId, int limit);

    /**
     * The endpoint served a {@code NOTIFICATIONS_GET} for this session (#51): ends its overflow episode
     * (the heal consumed the signal), so later drops raise a fresh {@code NOTIFICATION_GAP}.
     */
    void healServed(String sessionId);

    /** Release a session's delivery mailbox when it disconnects. */
    void forget(String sessionId);
}
