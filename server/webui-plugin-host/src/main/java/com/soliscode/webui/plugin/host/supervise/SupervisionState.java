/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

/**
 * Lifecycle/health state of a supervised source (plugin-host.md §Supervision). The supervisor drives a
 * single instance through these; every transition publishes a table-status event for the source's
 * tables so UI servers can show staleness.
 *
 * <ul>
 *   <li>{@link #NEW} — constructed, not yet started.</li>
 *   <li>{@link #STARTING} — {@code init → start} in progress.</li>
 *   <li>{@link #RUNNING} — started and healthy ({@code health() == UP}); tables are {@code LIVE}.</li>
 *   <li>{@link #DEGRADED} — started but {@code health() == DEGRADED}; tables are {@code STALE}, no
 *       restart yet (the source still serves, just impaired).</li>
 *   <li>{@link #RESTARTING} — a {@code DOWN}/exception tripped the restart policy; stopping and waiting
 *       out the backoff before the next start; tables are {@code STALE}.</li>
 *   <li>{@link #FAILED} — restart budget exhausted; parked (sticky) until operator action or metadata
 *       republish; tables are {@code ERROR}.</li>
 *   <li>{@link #STANDBY} — instantiated but not started, yielding to the active member of an
 *       {@code adapterGroup} (the active/standby lease lands in a later slice).</li>
 * </ul>
 */
public enum SupervisionState {
    /** Constructed, not yet started. */
    NEW,
    /** {@code init → start} in progress. */
    STARTING,
    /** Started and healthy; tables are {@code LIVE}. */
    RUNNING,
    /** Started but {@code health() == DEGRADED}; tables are {@code STALE}, and it still serves. */
    DEGRADED,
    /** Stopping and waiting out the backoff before the next start; tables are {@code STALE}. */
    RESTARTING,
    /** Restart budget exhausted; parked until operator action or metadata republish; tables are {@code ERROR}. */
    FAILED,
    /** Instantiated but not started, yielding to the active member of an {@code adapterGroup}. */
    STANDBY
}
