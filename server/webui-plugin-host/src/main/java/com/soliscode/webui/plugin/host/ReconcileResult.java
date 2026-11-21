/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Map;
import java.util.Set;

/**
 * The outcome of a {@link PluginHost#reconcile} (ADR-0021 / O7): which sources were started, stopped,
 * hot-patched in place, or restarted, and which per-source actions failed. A failure is contained to its
 * own source — peers are unaffected — and surfaced here rather than thrown, so the caller can log/alert on
 * a partial reconciliation. All collections are unmodifiable.
 *
 * @param started   ids of sources newly started (present in the desired set, not previously running)
 * @param stopped   ids of sources drained + stopped (no longer in the desired set)
 * @param patched   ids of sources whose config changed only in patchable keys and was adopted live
 * @param restarted ids of sources stopped + started for a non-patchable change (plugin/tables/throttle/
 *                  singleton, or a non-patchable config key)
 * @param failed    per-source failures (start/stop/patch/restart) that were contained; the source keeps
 *                  its prior state (a failed patch leaves the old config; a start that THREW leaves the
 *                  source absent — it self-cleans; a start that exceeded its deadline while a plugin
 *                  lifecycle call was blocked leaves an isolated, non-activating placeholder, fenced so it
 *                  tears down + unregisters if that call ever returns)
 */
public record ReconcileResult(Set<String> started, Set<String> stopped, Set<String> patched,
        Set<String> restarted, Map<String, Throwable> failed) {

    /** Copies each collection, so the result is unmodifiable and later changes to the inputs do not show. */
    public ReconcileResult {
        started = Set.copyOf(started);
        stopped = Set.copyOf(stopped);
        patched = Set.copyOf(patched);
        restarted = Set.copyOf(restarted);
        failed = Map.copyOf(failed);
    }

    /**
     * True when every per-source action succeeded.
     *
     * @return true when {@link #failed()} is empty
     */
    public boolean allSucceeded() {
        return failed.isEmpty();
    }
}
