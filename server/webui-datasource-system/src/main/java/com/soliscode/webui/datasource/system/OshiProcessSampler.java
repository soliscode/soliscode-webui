package com.soliscode.webui.datasource.system;

import java.util.ArrayList;
import java.util.List;

import oshi.SystemInfo;
import oshi.software.os.OSProcess;
import oshi.software.os.OperatingSystem;

/**
 * The production {@link ProcessSampler}: copies OSHI {@link OSProcess} counters into
 * {@link ProcessSample}s. Deliberately logic-free — CPU%, deltas, and identity handling live in
 * {@link SystemInfoPlugin} so they are testable without OSHI. Constructing this class is what
 * loads OSHI (and JNA's native library); {@link SystemInfoPlugin} defers that to source start
 * (ADR-0024 lazy-native invariant).
 */
final class OshiProcessSampler implements ProcessSampler {

    private final OperatingSystem os;

    OshiProcessSampler() {
        this.os = new SystemInfo().getOperatingSystem();
    }

    @Override
    public List<ProcessSample> sample() {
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
                    process.getStartTime()));
        }
        return samples;
    }

    private static String orEmpty(final String value) {
        return value == null ? "" : value;
    }
}
