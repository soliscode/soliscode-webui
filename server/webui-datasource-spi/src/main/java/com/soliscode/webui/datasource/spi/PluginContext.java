package com.soliscode.webui.datasource.spi;

import java.lang.System.Logger;

/**
 * Host-provided services for one source instance, handed to {@link DataSourcePlugin#init} and valid
 * until {@code stop} returns (plugin-spi.md). A plugin uses these instead of owning infrastructure.
 *
 * <p>M1.5 provides identity, config, a logger, and the scheduler — enough for the SUBSCRIBE slice.
 * Namespaced metrics, {@code raiseNotification}, and {@code tableStatus} land with the Plugin Host
 * (M4); they are additive and arrive as default methods or a wider context then.
 */
public interface PluginContext {

    /** The configured source id this instance serves (one plugin class, many sources). */
    String sourceId();

    Config config();

    /** SLF4J replaces this once the host owns logging; {@code System.Logger} keeps the SPI dep-free. */
    Logger logger();

    Scheduler scheduler();

    /**
     * Raise a server-originated notification (notification-service.md). The host stamps this source's id
     * and applies a per-source rate cap (a flood is coalesced into a summary, not dropped silently)
     * before delivery to entitled sessions. Default no-op for contexts that predate the host wiring.
     */
    default void raiseNotification(final NotificationSpec spec) {
        // no-op until the host supplies a notification-capable context
    }
}
