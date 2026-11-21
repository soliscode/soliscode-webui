/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

/**
 * One logical core (or the {@code total} aggregate) observed by a {@link SystemSampler} cpu sweep —
 * raw <b>cumulative</b> tick counters, no OSHI type (demo-system-app.md §Slice 2). The plugin
 * computes {@code percent = Δbusy/Δtotal × 100} between consecutive sweeps; the OSHI sampler only
 * sums tick categories into busy/total (representation knowledge, not delta logic).
 *
 * @param core       the series key: {@code total}, or {@code cpu0}…{@code cpuN}
 * @param busyTicks  cumulative non-idle ticks (total − idle − iowait)
 * @param totalTicks cumulative all-state ticks (the CPU% denominator)
 */
public record CpuSample(String core, long busyTicks, long totalTicks) {
}
