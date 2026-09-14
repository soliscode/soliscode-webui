package com.soliscode.webui.plugin.host;

import java.util.Set;

import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * A handle to a started source (plugin-host.md §Public interface). Exposes identity, live state, and
 * bus-demand-driven subscription opening.
 */
public interface SourceHandle {

    String sourceId();

    SupervisionState state();

    /**
     * Declare the set of tables demanded across the UI-server tier (full-set, idempotent). The host
     * opens the plugin's {@code subscribe} streams for newly-demanded tables this source serves and
     * closes those no longer demanded; tables this source does not serve are ignored. Subscriptions
     * open lazily here, never at start (plugin-host.md §Source instantiation).
     */
    void demand(Set<String> tableIds);

    /**
     * The scoped form (ADR-0035 §3): declare demand as {@linkplain TableScope scopes}, so a source
     * serving a parameterised table learns <em>which data</em> to load.
     *
     * <p>Full-set and idempotent exactly like {@link #demand}: a scope that stops being named is
     * released, its subscription closed and its rows evicted from the table's shared cache. A table
     * can be demanded at several scopes at once, and each is its own subscription.
     */
    void demandScopes(Set<TableScope> scopes);
}
