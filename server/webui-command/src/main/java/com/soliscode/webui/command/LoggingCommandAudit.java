/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.lang.System.Logger.Level;

/**
 * A development {@link CommandAudit} that logs submissions and outcomes (NON-PRODUCTION: the durable SQL
 * audit sink + bounded degraded buffer land with webui-audit). It reports {@code DURABLE} so the router
 * gates ACK normally; it never silently drops.
 */
public final class LoggingCommandAudit implements CommandAudit {

    private static final System.Logger LOG = System.getLogger(LoggingCommandAudit.class.getName());

    /** A logging audit; it holds no state. */
    public LoggingCommandAudit() {
        // nothing to initialize: every event goes straight to the logger
    }

    @Override
    public Disposition captureSubmission(final Submission submission) {
        LOG.log(Level.INFO, () -> "command submit: session=" + submission.sessionId()
                + " user=" + submission.userId() + " command=" + submission.commandId()
                + " route=" + submission.routeId()
                + (submission.groupId().isBlank() ? "" : " group=" + submission.groupId()));
        return Disposition.DURABLE;
    }

    @Override
    public void recordOutcome(final Outcome outcome) {
        LOG.log(Level.INFO, () -> "command outcome: route=" + outcome.routeId() + " " + outcome.result());
    }
}
