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
     */
    List<ProcessSample> processes(boolean includeIdentifying);

    /** Cumulative per-core tick counters plus the {@code total} aggregate. */
    List<CpuSample> cpu();

    /** The {@code physical} and {@code swap} pools. */
    List<MemorySample> memory();
}
