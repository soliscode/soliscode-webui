package com.soliscode.webui.datasource.system;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Smoke-tests the REAL OSHI sampler (demo-system-app.md §testing): on a host where OSHI can read
 * the system (Linux/macOS/Windows runners) each domain yields sane samples. {@code assumeTrue}
 * skips rather than fails on an exotic host — the deterministic fake-sampler tests carry the
 * coverage gate.
 */
class OshiSystemSamplerSmokeTest {

    private final OshiSystemSampler sampler = new OshiSystemSampler();

    @Test
    void aRealProcessSweepYieldsSaneSamples() {
        final List<ProcessSample> samples = sampler.processes();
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

    @Test
    void aRealCpuSweepYieldsTotalPlusPerCoreCumulativeTicks() {
        final List<CpuSample> samples = sampler.cpu();
        assumeTrue(samples.size() > 1, "OSHI returned no per-core ticks on this host; skipping");

        assertEquals("total", samples.get(0).core(), "the aggregate row leads the sweep");
        for (final CpuSample sample : samples) {
            assertTrue(sample.totalTicks() >= sample.busyTicks(), "busy ⊆ total ticks");
            assertTrue(sample.busyTicks() >= 0, "cumulative ticks are non-negative");
        }
    }

    @Test
    void aRealMemorySweepYieldsBothPoolsWithSaneBounds() {
        final List<MemorySample> samples = sampler.memory();
        assertEquals(List.of("physical", "swap"), samples.stream().map(MemorySample::id).toList());
        for (final MemorySample sample : samples) {
            assertTrue(sample.totalBytes() >= sample.availableBytes(), "available ⊆ total");
            assertTrue(sample.availableBytes() >= 0, "available is non-negative");
        }
    }
}
