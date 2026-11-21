/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Set;

import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * A handle to a started source (plugin-host.md §Public interface). Exposes identity, live state, and
 * bus-demand-driven subscription opening.
 */
public interface SourceHandle {

    /**
     * The source's configured id.
     *
     * @return the id from the source's definition
     */
    String sourceId();

    /**
     * The source's supervision state at the moment of the call.
     *
     * @return the current state; it can change as soon as this returns
     */
    SupervisionState state();

    /**
     * Declare the set of tables demanded across the UI-server tier (full-set, idempotent). The host
     * opens the plugin's {@code subscribe} streams for newly-demanded tables this source serves and
     * closes those no longer demanded; tables this source does not serve are ignored. Subscriptions
     * open lazily here, never at start (plugin-host.md §Source instantiation).
     *
     * @param tableIds every table id demanded right now, including ones this source does not serve
     */
    void demand(Set<String> tableIds);

    /**
     * The scoped form (ADR-0035 §3): declare demand as {@linkplain TableScope scopes}, so a source
     * serving a parameterised table learns <em>which data</em> to load.
     *
     * <p>Full-set and idempotent exactly like {@link #demand}: a scope that stops being named is
     * released, its subscription closed and its rows evicted from the table's shared cache. A table
     * can be demanded at several scopes at once, and each is its own subscription.
     *
     * @param scopes every scope demanded right now, including ones on tables this source does not serve
     */
    void demandScopes(Set<TableScope> scopes);
}
