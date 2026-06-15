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
}
