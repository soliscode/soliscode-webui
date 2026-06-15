package com.soliscode.webui.datasource.spi.support;

import java.lang.System.Logger;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.Scheduler;

/**
 * Reference {@link PluginContext} wiring a source id, a {@link MapConfig}, a {@code System.Logger},
 * and a {@link Scheduler} — used by the monolith and the plugin TCK until the Plugin Host supplies
 * the production context (M4).
 */
public final class SimplePluginContext implements PluginContext {

    private final String sourceId;
    private final Config config;
    private final Logger logger;
    private final Scheduler scheduler;

    public SimplePluginContext(final String id, final Map<String, String> configValues,
            final Scheduler taskScheduler) {
        this.sourceId = Objects.requireNonNull(id, "id");
        this.config = new MapConfig(Objects.requireNonNull(configValues, "configValues"));
        this.scheduler = Objects.requireNonNull(taskScheduler, "taskScheduler");
        this.logger = System.getLogger("plugin." + id);
    }

    @Override
    public String sourceId() {
        return sourceId;
    }

    @Override
    public Config config() {
        return config;
    }

    @Override
    public Logger logger() {
        return logger;
    }

    @Override
    public Scheduler scheduler() {
        return scheduler;
    }
}
