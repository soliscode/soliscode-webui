/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi.support;

import java.lang.System.Logger;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.Scheduler;

/**
 * Reference {@link PluginContext} wiring a source id, a {@link MapConfig}, a {@code System.Logger},
 * a {@link Scheduler}, and two optional sinks — used by the monolith and the plugin TCK.
 * {@code raiseNotification} forwards {@code (sourceId, spec)} to the injected raiser (the host's
 * rate-capped pipeline) and {@code invalidate} forwards {@code (sourceId, tableId, params)} to the
 * injected {@link Invalidator} (the host's debounced re-read). The shorter constructors leave each a
 * no-op, which is why a context built by a test can silently absorb an invalidation.
 */
public final class SimplePluginContext implements PluginContext {

    private final String sourceId;
    private volatile Config config;
    private final Logger logger;
    private final Scheduler scheduler;
    private final BiConsumer<String, NotificationSpec> raiser;
    private final Invalidator invalidator;

    /**
     * Where {@code invalidate} goes — {@code (sourceId, tableId, params)}.
     *
     * <p>Its own type rather than a {@code BiConsumer} because the SOURCE ID is not optional here: the
     * host routes an invalidation to the calling source's own runtime, and a signature that could not
     * carry it would invite routing by table id instead, which lets one source drive reads on another's
     * table (table ids are not source-private).
     */
    @FunctionalInterface
    public interface Invalidator {
        /**
         * Delivers one invalidation.
         *
         * @param sourceId the calling source's id, which the host routes on
         * @param tableId  the table whose scope is stale
         * @param params   the scope's params, as the source handed them over
         */
        void invalidate(String sourceId, String tableId, FieldMap params);
    }

    /**
     * A context whose notifications and invalidations are dropped.
     *
     * @param id            the source id; also names the logger {@code plugin.<id>}
     * @param configValues  the source's config, as raw strings
     * @param taskScheduler the scheduler the plugin runs its work on
     * @throws NullPointerException if any argument, or any config key or value, is null
     */
    public SimplePluginContext(final String id, final Map<String, String> configValues,
            final Scheduler taskScheduler) {
        this(id, configValues, taskScheduler, (source, spec) -> { });
    }

    /**
     * A context whose notifications go to {@code notificationRaiser} and whose invalidations are dropped.
     *
     * @param id                 the source id; also names the logger {@code plugin.<id>}
     * @param configValues       the source's config, as raw strings
     * @param taskScheduler      the scheduler the plugin runs its work on
     * @param notificationRaiser receives {@code (sourceId, spec)} for each raised notification
     * @throws NullPointerException if any argument, or any config key or value, is null
     */
    public SimplePluginContext(final String id, final Map<String, String> configValues,
            final Scheduler taskScheduler, final BiConsumer<String, NotificationSpec> notificationRaiser) {
        this(id, configValues, taskScheduler, notificationRaiser, (source, table, params) -> { });
    }

    /**
     * A context with both sinks wired.
     *
     * @param id                 the source id; also names the logger {@code plugin.<id>}
     * @param configValues       the source's config, as raw strings
     * @param taskScheduler      the scheduler the plugin runs its work on
     * @param notificationRaiser receives {@code (sourceId, spec)} for each raised notification
     * @param scopeInvalidator   receives {@code (sourceId, tableId, params)} for each invalidation
     * @throws NullPointerException if any argument, or any config key or value, is null
     */
    public SimplePluginContext(final String id, final Map<String, String> configValues,
            final Scheduler taskScheduler, final BiConsumer<String, NotificationSpec> notificationRaiser,
            final Invalidator scopeInvalidator) {
        this.sourceId = Objects.requireNonNull(id, "id");
        this.config = new MapConfig(Objects.requireNonNull(configValues, "configValues"));
        this.scheduler = Objects.requireNonNull(taskScheduler, "taskScheduler");
        this.raiser = Objects.requireNonNull(notificationRaiser, "notificationRaiser");
        this.invalidator = Objects.requireNonNull(scopeInvalidator, "scopeInvalidator");
        this.logger = System.getLogger("plugin." + id);
    }

    /** Forwards {@code (sourceId, tableId, params)} — the id is the host's routing key, not the table. */
    @Override
    public void invalidate(final String tableId, final FieldMap params) {
        invalidator.invalidate(sourceId, tableId, params);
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
     *
     * @param configValues the source's current config, as raw strings
     * @throws NullPointerException if {@code configValues}, or any key or value in it, is null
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
