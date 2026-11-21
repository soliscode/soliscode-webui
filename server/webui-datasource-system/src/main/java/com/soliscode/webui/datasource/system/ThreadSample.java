/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

/**
 * One thread of one process, observed by a {@link SystemSampler} sweep — raw values only, no OSHI
 * type (demo-system-app.md §sampler seam).
 *
 * <p><strong>Why this table is parameterised (ADR-0035 §1).</strong> The test for a param is whether
 * the source would have to invent a value to proceed, and here it plainly would: a host runs tens of
 * thousands of threads, and "all threads" is not a listing anyone asked for. Threads of <em>one</em>
 * process is a single cheap read. So {@code pid} is a param — it says which data exists — rather than
 * a filter over a table that was already materialised.
 *
 * <p><strong>Exposure.</strong> A thread carries no command line, no path and no environment, so the
 * minimised column posture demo-system already takes for processes is preserved here by the shape of
 * the data rather than by a redaction step. There is nothing on this table to opt into.
 *
 * @param pid          the owning process id — the param's column, and half the key
 * @param tid          the OS thread id — the other half of the key
 * @param name         the thread name, where the platform reports one — which macOS does NOT. A probe
 *                     over six processes found OSHI returning an empty name for every thread there,
 *                     so demo-system does not display this column. Linux and Windows do populate it,
 *                     which is why it survives in the schema
 * @param state        the scheduler state name (e.g. {@code RUNNING}, {@code SLEEPING})
 * @param priority     the platform's thread priority
 * @param kernelTimeMs cumulative kernel-mode CPU time, milliseconds
 * @param userTimeMs   cumulative user-mode CPU time, milliseconds
 * @param upTimeMs     time since the thread started, milliseconds (the CPU% denominator)
 * @param startTimeMs  thread start time, epoch milliseconds (tid-reuse discriminator)
 */
public record ThreadSample(long pid, long tid, String name, String state, long priority,
        long kernelTimeMs, long userTimeMs, long upTimeMs, long startTimeMs) {
}
