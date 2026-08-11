package com.soliscode.webui.datasource.system;

/**
 * One process observed by a {@link ProcessSampler} sweep — raw values only, no OSHI type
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
 */
public record ProcessSample(long pid, String name, String user, String state,
        long kernelTimeMs, long userTimeMs, long upTimeMs,
        long rssBytes, long threadCount, long startTimeMs) {
}
