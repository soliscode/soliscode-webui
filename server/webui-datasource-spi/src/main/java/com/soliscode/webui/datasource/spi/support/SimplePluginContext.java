package com.soliscode.webui.datasource.spi.support;

import java.lang.System.Logger;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.Scheduler;

/**
 * Reference {@link PluginContext} wiring a source id, a {@link MapConfig}, a {@code System.Logger},
 * a {@link Scheduler}, and an optional notification raiser — used by the monolith and the plugin TCK.
 * {@code raiseNotification} forwards {@code (sourceId, spec)} to the injected raiser (the host's
 * rate-capped pipeline); the no-raiser constructor leaves it a no-op.
 */
public final class SimplePluginContext implements PluginContext {

    private final String sourceId;
    private volatile Config config;
    private final Logger logger;
    private final Scheduler scheduler;
    private final BiConsumer<String, NotificationSpec> raiser;

    public SimplePluginContext(final String id, final Map<String, String> configValues,
            final Scheduler taskScheduler) {
        this(id, configValues, taskScheduler, (source, spec) -> { });
    }

    public SimplePluginContext(final String id, final Map<String, String> configValues,
            final Scheduler taskScheduler, final BiConsumer<String, NotificationSpec> notificationRaiser) {
        this.sourceId = Objects.requireNonNull(id, "id");
        this.config = new MapConfig(Objects.requireNonNull(configValues, "configValues"));
        this.scheduler = Objects.requireNonNull(taskScheduler, "taskScheduler");
        this.raiser = Objects.requireNonNull(notificationRaiser, "notificationRaiser");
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

    /**
     * Replace the config this context reports (host use only, ADR-0021 / O7): after a source is hot-patched,
     * a later supervisor restart re-inits the plugin from the current (patched) config, not the values it
     * was first started with. Not called by plugins.
     */
    public void updateConfig(final Map<String, String> configValues) {
        this.config = new MapConfig(Map.copyOf(Objects.requireNonNull(configValues, "configValues")));
    }

    @Override
    public Logger logger() {
        return logger;
    }

    @Override
    public Scheduler scheduler() {
        return scheduler;
    }

    @Override
    public void raiseNotification(final NotificationSpec spec) {
        raiser.accept(sourceId, spec);
    }
}
