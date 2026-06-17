package com.soliscode.webui.plugin.host;

import com.soliscode.webui.plugin.host.supervise.SupervisionState;

/**
 * A running source's id and current supervision state, for {@code /health/ready} and metrics
 * (plugin-host.md §Public interface).
 */
public record SourceStatus(String sourceId, SupervisionState state) {
}
