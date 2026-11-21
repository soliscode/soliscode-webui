/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.util.List;

/**
 * A server-produced notification (notification-service.md). {@code appId} scopes delivery to that
 * application's sessions (audiences never cross apps); {@code tsMicros} is epoch microseconds. The
 * fan-out resolves {@code audience} against connected sessions and delivers in order per session.
 *
 * @param id         the notification's id; the client dedupes by it
 * @param severity   how prominently the client presents it
 * @param title      the headline
 * @param body       the detail text
 * @param eventClass the producer-declared class keying client sounds/UX, e.g. {@code client.update}
 *                   or {@code notification.fill}
 * @param audience   who receives it, resolved against connected sessions of {@code appId}
 * @param actions    the row actions offered on it; null is taken as none, and the list is copied
 * @param tsMicros   when it was raised, epoch microseconds
 * @param appId      the application whose sessions it is scoped to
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

    /** Normalises {@code actions}: a null list becomes empty, and any other is copied immutably. */
    public NotificationEvent {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }
}
