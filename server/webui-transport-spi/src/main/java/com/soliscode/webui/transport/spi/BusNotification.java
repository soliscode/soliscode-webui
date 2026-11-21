/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.List;

/**
 * A plugin/system notification crossing the bus from an adapter to the UI servers (notification-service.md;
 * issue #52). A self-contained transport schema (no datasource-SPI dependency): {@code severity} is the
 * {@code NotificationSeverity} enum NAME. The adapter stamps {@code id} + {@code tsMicros} at publish so an
 * at-least-once redelivery carries the same {@code id} and the client dedupes on it (notifications are an
 * ORDERED, non-conflatable event class; a miss is healed by {@code recent()} backfill, not re-snapshot).
 *
 * @param id         the notification id, stamped by the publishing adapter (stable across redelivery)
 * @param sourceId   the raising plugin/source id
 * @param severity   the {@code NotificationSeverity} name (INFO | SUCCESS | WARNING | ERROR | CRITICAL)
 * @param title      the notification title
 * @param body       the notification body
 * @param eventClass the event class (keys client sounds/UX; e.g. {@code notification.fill})
 * @param actions    the notification actions (defensively copied to an immutable list)
 * @param tsMicros   the publish timestamp, epoch microseconds
 */
public record BusNotification(String id, String sourceId, String severity, String title, String body,
        String eventClass, List<BusNotificationAction> actions, long tsMicros) {

    /** Copies {@code actions}; a {@code null} list becomes empty. */
    public BusNotification {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }
}
