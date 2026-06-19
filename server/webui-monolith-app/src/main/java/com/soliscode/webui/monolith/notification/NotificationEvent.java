package com.soliscode.webui.monolith.notification;

import java.util.List;

/**
 * A server-produced notification (notification-service.md). {@code appId} scopes delivery to that
 * application's sessions (audiences never cross apps); {@code tsMicros} is epoch microseconds. The
 * fan-out resolves {@code audience} against connected sessions and delivers in order per session.
 */
public record NotificationEvent(
        String id,
        Severity severity,
        String title,
        String body,
        String eventClass,
        Audience audience,
        List<NotificationAction> actions,
        long tsMicros,
        String appId) {

    public NotificationEvent {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }
}
