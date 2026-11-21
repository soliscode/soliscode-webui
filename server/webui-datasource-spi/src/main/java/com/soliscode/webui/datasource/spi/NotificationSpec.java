/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.List;

/**
 * A notification a plugin raises via {@link PluginContext#raiseNotification} (plugin-spi.md). The host
 * stamps the {@code sourceId} and {@code eventClass} keys client sounds/UX (doc 07). The host applies a
 * per-source rate cap (a flood is coalesced into a summary, not dropped silently) before delivery.
 *
 * @param severity   how severe the notification is
 * @param title      the one-line headline
 * @param body       the longer text under the title; empty for none
 * @param eventClass the event class the client keys sounds and UX on (e.g. {@code notification.fill})
 * @param actions    the row actions offered on the notification; {@code null} is taken as none
 */
public record NotificationSpec(
        NotificationSeverity severity,
        String title,
        String body,
        String eventClass,
        List<NotificationAction> actions) {

    /** Takes an unmodifiable copy of {@code actions}, treating {@code null} as no actions. */
    public NotificationSpec {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }

    /**
     * A minimal notification with no body or actions.
     *
     * @param severity   how severe the notification is
     * @param title      the one-line headline
     * @param eventClass the event class the client keys sounds and UX on
     * @return a notification with an empty body and no actions
     */
    public static NotificationSpec of(final NotificationSeverity severity, final String title,
            final String eventClass) {
        return new NotificationSpec(severity, title, "", eventClass, List.of());
    }
}
