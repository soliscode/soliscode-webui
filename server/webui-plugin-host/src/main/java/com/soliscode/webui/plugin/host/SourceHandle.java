package com.soliscode.webui.plugin.host;

import com.soliscode.webui.plugin.host.supervise.SupervisionState;

/**
 * A handle to a started source (plugin-host.md §Public interface). Exposes identity and live state;
 * bus-demand-driven subscription opening ({@code demand(Set<String>)}) lands with the ingest-wiring
 * slice.
 */
public interface SourceHandle {

    String sourceId();

    SupervisionState state();
}
