/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.lang.System.Logger;

import com.soliscode.webui.common.field.FieldMap;

/**
 * Host-provided services for one source instance, handed to {@link DataSourcePlugin#init} and valid
 * until {@code stop} returns (plugin-spi.md). A plugin uses these instead of owning infrastructure.
 *
 * <p>M1.5 provides identity, config, a logger, and the scheduler — enough for the SUBSCRIBE slice.
 * Namespaced metrics, {@code raiseNotification}, and {@code tableStatus} land with the Plugin Host
 * (M4); they are additive and arrive as default methods or a wider context then.
 */
public interface PluginContext {

    /**
     * The configured source id this instance serves (one plugin class, many sources).
     *
     * @return the source id, as named in the metadata
     */
    String sourceId();

    /**
     * This source's configuration.
     *
     * @return the source's config, with environment placeholders resolved
     */
    Config config();

    /**
     * SLF4J replaces this once the host owns logging; {@code System.Logger} keeps the SPI dep-free.
     *
     * @return a logger named for this source
     */
    Logger logger();

    /**
     * The host-owned scheduler, the only way this plugin runs work of its own.
     *
     * @return the scheduler for this source's tasks
     */
    Scheduler scheduler();

    /**
     * Raise a server-originated notification (notification-service.md). The host stamps this source's id
     * and applies a per-source rate cap (a flood is coalesced into a summary, not dropped silently)
     * before delivery to entitled sessions. Default no-op for contexts that predate the host wiring.
     *
     * @param spec the notification to raise
     */
    default void raiseNotification(final NotificationSpec spec) {
        // no-op until the host supplies a notification-capable context
    }

    /**
     * Tell the host that what it holds for one scope of {@code tableId} is stale (ADR-0035 §4, slice 9).
     *
     * <p>The source sends <strong>no data</strong>, just the fact: the framework owns the re-read and
     * the diff, which is the whole of §4's bargain — a pull source implements {@code snapshot} and
     * holds nothing, and in exchange it never re-implements polling, backoff or diffing.
     *
     * <p><strong>Hand back the {@link FieldMap} you were given.</strong> The scope is matched by
     * content <em>and value type</em>, so params rebuilt from scratch — a {@code 1} where the host
     * holds a {@code 1L} — match nothing and the call is silently a no-op. The one you received in
     * {@link SnapshotRequest#params()} always matches.
     *
     * <p>No-ops, all of them ordinary rather than faults: a scope nobody holds (it was released while
     * your event was in flight), a table this source does not serve, and a push table, which has no
     * materialisation to re-read. Each is logged at DEBUG naming the scope, because "correct race" and
     * "this never worked" are otherwise the same observation.
     *
     * <p><strong>Call it per change, not per read you want.</strong> The host debounces per scope, so
     * a burst becomes one read now and one when the floor expires — a watch fires many times for one
     * logical edit, and every watching source would otherwise need its own debounce and get it subtly
     * different.
     *
     * <p><strong>Calling this requires the SPI version that introduced it.</strong> Unlike the methods
     * the host calls ON a plugin, this one the plugin calls on the HOST, and a plugin jar does not
     * carry the SPI — it links the host's. A plugin that uses this while declaring an older version
     * loads and then fails with {@code NoSuchMethodError} at the first call, contained and logged.
     * Declare the version you built against.
     *
     * @param tableId the table whose scope is stale, as named in the metadata
     * @param params  the scope's params: pass back the {@link FieldMap} received in
     *                {@link SnapshotRequest#params()}, since one rebuilt with other value types matches nothing
     */
    default void invalidate(final String tableId, final FieldMap params) {
        // no-op until the host supplies an invalidation-capable context
    }
}
