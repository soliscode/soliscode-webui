package com.soliscode.webui.datasource.system;

import java.util.List;

/**
 * The OSHI seam (demo-system-app.md): every OSHI call lives behind this interface, so all plugin
 * logic — delta computation, CPU% between samples, pid-reuse handling, cap eviction — is tested
 * against deterministic fakes with no native code involved. The production implementation is
 * {@link OshiProcessSampler}, created lazily when the host starts the source (never at class load
 * or plugin construction — the ADR-0024 lazy-native invariant).
 */
public interface ProcessSampler {

    /** One sweep of the host's process table. A thrown RuntimeException fails that sweep only. */
    List<ProcessSample> sample();
}
