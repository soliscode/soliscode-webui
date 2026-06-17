package com.soliscode.webui.plugin.host;

import java.util.Set;

import com.soliscode.webui.plugin.host.supervise.SupervisionState;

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
}
