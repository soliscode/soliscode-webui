/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

import java.util.ArrayList;
import java.util.List;

import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.hardware.GlobalMemory;
import oshi.software.os.OSProcess;
import oshi.software.os.OSThread;
import oshi.software.os.OperatingSystem;

/**
 * The production {@link SystemSampler}: copies OSHI counters into the seam records. Deliberately
 * logic-free — CPU%, deltas, and identity handling live in {@link SystemInfoPlugin} so they are
 * testable without OSHI; the one representation concern here is summing OSHI's per-state cpu tick
 * array into busy/total (busy = total − idle − iowait). Constructing this class is what loads OSHI
 * (and JNA's native library); {@link SystemInfoPlugin} defers that to source start (ADR-0024
 * lazy-native invariant).
 */
final class OshiSystemSampler implements SystemSampler {

    /**
     * The whole-machine core label, alongside {@code cpu0}…{@code cpuN}. Since #136 it is a
     * {@code core} column VALUE — one history row per sweep like any other core, collapsing to one
     * derived {@code cpu} row — not that table's record key, and it no longer sorts last.
     */
    static final String TOTAL_CORE = "total";
    static final String PHYSICAL_MEMORY = "physical";
    static final String SWAP_MEMORY = "swap";

    private final OperatingSystem os;
    private final CentralProcessor processor;
    private final GlobalMemory memory;

    OshiSystemSampler() {
        final SystemInfo info = new SystemInfo();
        this.os = info.getOperatingSystem();
        this.processor = info.getHardware().getProcessor();
        this.memory = info.getHardware().getMemory();
    }

    @Override
    public List<ProcessSample> processes(final boolean includeIdentifying) {
        final List<OSProcess> processes = os.getProcesses(null, null, 0);
        final List<ProcessSample> samples = new ArrayList<>(processes.size());
        for (final OSProcess process : processes) {
            samples.add(new ProcessSample(
                    process.getProcessID(),
                    orEmpty(process.getName()),
                    orEmpty(process.getUser()),
                    process.getState() == null ? "" : process.getState().name(),
                    process.getKernelTime(),
                    process.getUserTime(),
                    process.getUpTime(),
                    process.getResidentSetSize(),
                    process.getThreadCount(),
                    process.getStartTime(),
                    // The four below come off the SAME `getProcesses` batch — no extra syscall per
                    // process, which is what makes the detail columns affordable on every sweep.
                    //
                    // The three identifying ones are not READ at all when the deployment opted out.
                    // Blanking them downstream would still have materialised argv on the heap, and a
                    // secret that was never read cannot be leaked by a later change to a log line, an
                    // audit record, or a heap dump.
                    includeIdentifying ? orEmpty(process.getCommandLine()) : "",
                    includeIdentifying ? orEmpty(process.getPath()) : "",
                    includeIdentifying ? orEmpty(process.getCurrentWorkingDirectory()) : "",
                    process.getParentProcessID(),
                    process.getPriority(),
                    process.getVirtualSize(),
                    process.getOpenFiles()));
        }
        return samples;
    }

    @Override
    public List<ThreadSample> threads(final long pid) {
        // ONE process, by pid — the scoped read the param exists to make possible. `getProcess`
        // returns null for a pid that has exited, which is an ordinary outcome between a click and a
        // sweep, not a fault: an empty list says "this process has no threads to show" and the
        // subscription's own diff turns that into deletes.
        final OSProcess process = os.getProcess((int) pid);
        if (process == null) {
            return List.of();
        }
        final List<OSThread> details = process.getThreadDetails();
        final List<ThreadSample> samples = new ArrayList<>(details.size());
        for (final OSThread thread : details) {
            samples.add(new ThreadSample(
                    pid,
                    thread.getThreadId(),
                    orEmpty(thread.getName()),
                    thread.getState() == null ? "" : thread.getState().name(),
                    thread.getPriority(),
                    thread.getKernelTime(),
                    thread.getUserTime(),
                    thread.getUpTime(),
                    thread.getStartTime()));
        }
        return samples;
    }

    @Override
    public List<CpuSample> cpu() {
        final long[] system = processor.getSystemCpuLoadTicks();
        final long[][] perCore = processor.getProcessorCpuLoadTicks();
        final List<CpuSample> samples = new ArrayList<>(perCore.length + 1);
        samples.add(sample(TOTAL_CORE, system));
        for (int core = 0; core < perCore.length; core++) {
            samples.add(sample("cpu" + core, perCore[core]));
        }
        return samples;
    }

    @Override
    public List<MemorySample> memory() {
        final long swapTotal = memory.getVirtualMemory().getSwapTotal();
        final long swapUsed = memory.getVirtualMemory().getSwapUsed();
        return List.of(
                new MemorySample(PHYSICAL_MEMORY, memory.getTotal(), memory.getAvailable()),
                new MemorySample(SWAP_MEMORY, swapTotal, swapTotal - swapUsed));
    }

    /** Sum one OSHI tick array (indexed by {@code CentralProcessor.TickType}) into busy/total. */
    private static CpuSample sample(final String core, final long[] ticks) {
        long total = 0;
        for (final long tick : ticks) {
            total += tick;
        }
        final long idle = ticks[CentralProcessor.TickType.IDLE.getIndex()]
                + ticks[CentralProcessor.TickType.IOWAIT.getIndex()];
        return new CpuSample(core, total - idle, total);
    }

    private static String orEmpty(final String value) {
        return value == null ? "" : value;
    }
}
