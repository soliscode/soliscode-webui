/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import com.soliscode.webui.plugin.host.supervise.SupervisionState;

/**
 * A running source's id and current supervision state, for {@code /health/ready} and metrics
 * (plugin-host.md §Public interface).
 *
 * @param sourceId the source's configured id
 * @param state    its supervision state when the status was taken
 */
public record SourceStatus(String sourceId, SupervisionState state) {
}
