/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

import java.util.List;

/**
 * The OSHI seam (demo-system-app.md): every OSHI call lives behind this interface, so all plugin
 * logic — delta computation, CPU% between samples, pid-reuse handling, cap eviction — is tested
 * against deterministic fakes with no native code involved. One seam serves all three slice
 * domains (processes, per-core cpu, memory pools); the production implementation is
 * {@link OshiSystemSampler}, created lazily when the host starts the source (never at class load
 * or plugin construction — the ADR-0024 lazy-native invariant).
 */
public interface SystemSampler {

    /**
     * One sweep of the host's process table. A thrown RuntimeException fails that sweep only.
     *
     * @param includeIdentifying whether to read the IDENTIFYING fields — command line, executable
     *     path, working directory. When false a sampler must leave them empty and <b>must not read
     *     them at all</b>: redacting them afterwards would still have materialised argv, which is
     *     what the deployment asked not to happen (demo-system-app.md §Exposure). The plugin blanks
     *     them again on the way in, because a sampler is a seam and a seam is not a guarantee.
     * @return one sample per process in the host's process table
     */
    List<ProcessSample> processes(boolean includeIdentifying);

    /**
     * The threads of ONE process (ADR-0035): the scoped read a parameterised table needs.
     *
     * <p>There is deliberately no "all threads" call. A host runs tens of thousands of threads and
     * nobody asked for that listing; the whole point of the param is that the source is told which
     * process before it reads anything. A pid that no longer exists yields an empty list rather than
     * an error — a process can exit between the click and the sweep, and that is not a fault.
     *
     * @param pid the process whose threads to read
     * @return one sample per thread of that process; empty if the process no longer exists
     */
    List<ThreadSample> threads(long pid);

    /**
     * Cumulative per-core tick counters plus the {@code total} aggregate.
     *
     * @return one sample per logical core ({@code cpu0}…{@code cpuN}) and one for {@code total}
     */
    List<CpuSample> cpu();

    /**
     * The {@code physical} and {@code swap} pools.
     *
     * @return one sample per pool
     */
    List<MemorySample> memory();
}
