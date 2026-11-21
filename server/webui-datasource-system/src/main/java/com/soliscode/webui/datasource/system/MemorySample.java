/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

/**
 * One memory pool observed by a {@link SystemSampler} sweep (demo-system-app.md §Slice 2). The
 * sampler normalizes both pools to the same (total, available) shape; the plugin computes
 * {@code used = total − available}.
 *
 * @param id             the row key: {@code physical} or {@code swap}
 * @param totalBytes     pool capacity
 * @param availableBytes bytes not in use
 */
public record MemorySample(String id, long totalBytes, long availableBytes) {
}
