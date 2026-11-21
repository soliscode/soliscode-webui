/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

/**
 * Admission control for command submissions (command-router.md): a per-session rate/limit gate. A real
 * implementation lands with the security module; the router calls it and rejects with {@code RATE_LIMITED}
 * when denied. The default admits everything.
 */
@FunctionalInterface
public interface CommandAdmission {

    /** The default gate: admits every submission from every session (no rate limiting). */
    CommandAdmission ALLOW_ALL = sessionId -> true;

    /**
     * Decides whether a session's command submission is admitted.
     *
     * @param sessionId the submitting session
     * @return true to admit the command, false to reject it as rate-limited.
     */
    boolean tryAdmit(String sessionId);
}
