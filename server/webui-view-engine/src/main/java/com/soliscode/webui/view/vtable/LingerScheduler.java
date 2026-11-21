/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

/**
 * Schedules a shared virtual table's linger teardown (doc 06 §Virtual table model /
 * subscription-manager.md: a brief unsubscribe/resubscribe — a panel close+reopen, a resume window, a
 * drain wave — should not rebuild the evaluation). {@link VirtualTableRegistry} calls
 * {@link #scheduleTeardown} when a table's last lease is released; a re-acquire before the linger window
 * elapses {@link Handle#cancel}s it, so the instance is reused rather than torn down and rebuilt.
 *
 * <p>Injecting this (rather than a fixed timer) keeps the linger window a policy decision and makes the
 * registry deterministically testable — a test drives teardown by hand instead of waiting out a clock.
 */
public interface LingerScheduler {

    /**
     * Schedule {@code teardown} to run after the linger window; the returned handle cancels it.
     *
     * @param teardown the registry's expiry, which closes the table only if it is still idle and current
     * @return the handle that cancels the pending teardown
     */
    Handle scheduleTeardown(Runnable teardown);

    /** A pending teardown; cancelled when the table is re-acquired within the linger window. */
    interface Handle {
        /** Cancel the pending teardown — idempotent, and a no-op if it has already run. */
        void cancel();
    }
}
