/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

/**
 * One process observed by a {@link SystemSampler} sweep — raw values only, no OSHI type
 * (demo-system-app.md §sampler seam). The time counters are <b>cumulative</b> per process, so the
 * plugin computes CPU% between two consecutive samples of the same {@code (pid, startTimeMs)}
 * identity; a recycled pid is detected by a changed {@code startTimeMs}.
 *
 * @param pid          the OS process id (the table key)
 * @param name         the short process name (may be empty without privileges)
 * @param user         the owning user (may be empty without privileges)
 * @param state        the scheduler state name (e.g. {@code RUNNING}, {@code SLEEPING})
 * @param kernelTimeMs cumulative kernel-mode CPU time, milliseconds
 * @param userTimeMs   cumulative user-mode CPU time, milliseconds
 * @param upTimeMs     time since process start, milliseconds (the CPU% denominator)
 * @param rssBytes     resident set size, bytes
 * @param threadCount  current thread count
 * @param startTimeMs  process start time, epoch milliseconds (pid-reuse discriminator)
 * @param commandLine  the full command line; IDENTIFYING, so empty unless the sweep was asked to read
 *                     identifying fields (see {@link SystemSampler#processes(boolean)})
 * @param path         the executable's path; IDENTIFYING, empty under the same rule
 * @param workingDirectory the process's current working directory; IDENTIFYING, empty under the same rule
 * @param parentPid    the parent process id
 * @param priority     the platform's process priority
 * @param virtualBytes virtual memory size, bytes
 * @param openFiles    open file handles, or {@code -1} where the platform does not report it
 */
public record ProcessSample(long pid, String name, String user, String state,
        long kernelTimeMs, long userTimeMs, long upTimeMs,
        long rssBytes, long threadCount, long startTimeMs,
        String commandLine, String path, String workingDirectory,
        long parentPid, long priority, long virtualBytes, long openFiles) {

    /**
     * The DETAIL fields (#180 slice 3): everything the list view does not show, for the record view
     * that shows one process.
     *
     * <p>They live on the same table rather than a second one, and on the same sweep rather than a
     * slower one, because of how this plugin streams: it seeds full rows and then sends PATCHES for
     * changed fields only. A command line or an executable path never changes for the life of a pid,
     * so these columns cost one seed and nothing afterwards — while a second table would stream every
     * process again to serve a panel that shows one.
     *
     * <p>They cost no extra syscalls either: OSHI populates all seven on the {@code OSProcess}
     * objects returned by the single {@code getProcesses} batch the sweep already makes.
     *
     * <p>{@code openFiles} is {@code -1} where the platform does not report it, which is OSHI's own
     * convention and is left as it is: a zero would be a measurement, and this is the absence of one.
     */
    public ProcessSample {
    }
}
