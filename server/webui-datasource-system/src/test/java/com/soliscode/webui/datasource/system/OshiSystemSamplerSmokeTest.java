/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
        final List<ProcessSample> samples = sampler.processes(true);
        assumeTrue(!samples.isEmpty(), "OSHI returned no processes on this host; skipping");

        for (final ProcessSample sample : samples) {
            assertTrue(sample.pid() >= 0, "pid is non-negative");
            assertTrue(sample.kernelTimeMs() >= 0, "kernel time is non-negative");
            assertTrue(sample.userTimeMs() >= 0, "user time is non-negative");
            assertTrue(sample.threadCount() >= 0, "thread count is non-negative");
        }
        // The opted-OUT sweep reads the identifying fields not at all — asserted against the REAL
        // sampler, because "we do not call the getter" is a claim about this class and not about the
        // record it builds (#180 slice 3).
        for (final ProcessSample sample : sampler.processes(false)) {
            assertTrue(sample.commandLine().isEmpty(), "command line must not be read when opted out");
            assertTrue(sample.path().isEmpty(), "path must not be read when opted out");
            assertTrue(sample.workingDirectory().isEmpty(), "cwd must not be read when opted out");
        }
        assertTrue(samples.stream().anyMatch(sample -> !sample.name().isEmpty()),
                "at least one process has a readable name");
    }

    /**
     * The scoped thread read: this JVM's own threads, each stamped with the pid asked about, and none
     * for a pid with no process (an exited one between a click and a sweep is ordinary, not a fault).
     */
    @Test
    void aRealThreadReadIsOneProcessesAndEmptyForAGonePid() {
        final long self = ProcessHandle.current().pid();
        // No OS allows a pid this high (Linux caps pid_max at 2^22, macOS at 99999).
        assertEquals(List.of(), sampler.threads(Integer.MAX_VALUE - 1L));
        final List<ThreadSample> threads = sampler.threads(self);
        assumeTrue(!threads.isEmpty(), "OSHI returned no thread details on this host; skipping");
        for (final ThreadSample thread : threads) {
            assertEquals(self, thread.pid(), "every row is the asked-about process's");
            assertTrue(!thread.state().isEmpty(), "a live thread has a state");
        }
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
