package com.soliscode.webui.datasource.system;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Smoke-tests the REAL OSHI sampler (demo-system-app.md §testing): on a host where OSHI can read the
 * process table (Linux/macOS/Windows runners) a sweep yields sane samples. {@code assumeTrue} skips
 * rather than fails on an exotic host — the deterministic fake-sampler tests carry the coverage gate.
 */
class OshiProcessSamplerSmokeTest {

    @Test
    void aRealSweepYieldsSaneSamples() {
        final List<ProcessSample> samples = new OshiProcessSampler().sample();
        assumeTrue(!samples.isEmpty(), "OSHI returned no processes on this host; skipping");

        for (final ProcessSample sample : samples) {
            assertTrue(sample.pid() >= 0, "pid is non-negative");
            assertTrue(sample.kernelTimeMs() >= 0, "kernel time is non-negative");
            assertTrue(sample.userTimeMs() >= 0, "user time is non-negative");
            assertTrue(sample.threadCount() >= 0, "thread count is non-negative");
        }
        assertTrue(samples.stream().anyMatch(sample -> !sample.name().isEmpty()),
                "at least one process has a readable name");
    }
}
