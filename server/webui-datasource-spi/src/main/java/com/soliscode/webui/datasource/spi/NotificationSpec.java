package com.soliscode.webui.datasource.spi;

import java.util.List;

/**
 * A notification a plugin raises via {@link PluginContext#raiseNotification} (plugin-spi.md). The host
 * stamps the {@code sourceId} and {@code eventClass} keys client sounds/UX (doc 07). The host applies a
 * per-source rate cap (a flood is coalesced into a summary, not dropped silently) before delivery.
 */
public record NotificationSpec(
        NotificationSeverity severity,
        String title,
        String body,
        String eventClass,
        List<NotificationAction> actions) {

    public NotificationSpec {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }

    /** A minimal info notification with no body or actions. */
    public static NotificationSpec of(final NotificationSeverity severity, final String title,
            final String eventClass) {
        return new NotificationSpec(severity, title, "", eventClass, List.of());
    }
}
