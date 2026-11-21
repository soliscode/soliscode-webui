/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import com.soliscode.webui.datasource.spi.Plugin;

/**
 * Notified by a {@link SourceSupervisor} as the supervised plugin instance enters and leaves service,
 * so the host can (re)open and drop the per-source ingest subscriptions across the restart cycle
 * (plugin-host.md §Source instantiation: "subscriptions toward the plugin are opened lazily on bus
 * demand"). A single instance is in service at a time; {@link #onActivate} and {@link #onDeactivate}
 * alternate strictly (activate, deactivate, activate, …), each fired once per instance.
 *
 * <p>Callbacks run on the supervisor's transition monitor — the same monitor under which {@code start()}
 * and {@code health()} already run — so an implementation must not block on it or call back into the
 * supervisor (no {@code start}/{@code stop}). It should do only the bookkeeping needed to track the
 * active instance and open/drop subscriptions; the supervisor relies on the alternation, not on
 * fast return, for correctness.
 */
public interface InstanceListener {

    /** Does nothing; the default when a supervisor has no ingest wiring (e.g. status-only sources). */
    InstanceListener NOOP = new InstanceListener() {
        @Override
        public void onActivate(final Plugin instance) {
        }

        @Override
        public void onDeactivate() {
        }
    };

    /**
     * A fresh instance has completed {@code start()} and is now the active serving instance — declared
     * capabilities (e.g. {@code subscribe}) may be invoked on it. Fired once per instance, before its
     * first health evaluation, so subscriptions open as soon as the instance is usable rather than
     * waiting on the backend to report healthy.
     *
     * @param instance the started instance now in service
     */
    void onActivate(Plugin instance);

    /**
     * The active instance is leaving service (restart or stop) and is about to be stopped. Any
     * subscription opened on it dies with its {@code stop()}, so the listener drops those handles
     * without closing them. Fired once per instance, only for an instance that was {@link #onActivate
     * activated}.
     */
    void onDeactivate();
}
