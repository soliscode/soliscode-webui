/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

/**
 * Severity of an audit event (repository-and-audit.md / doc 10). Server-assigned at enrichment — most
 * user actions are {@link #INFO}; command rejects/timeouts and authorization denials are {@link
 * #WARNING}; sink/security failures escalate to {@link #ERROR}/{@link #CRITICAL}.
 */
public enum AuditSeverity {
    /** Routine: most user actions. */
    INFO,
    /** A refusal or an incomplete action: command rejects and timeouts, authorization denials. */
    WARNING,
    /** An escalated sink or security failure. */
    ERROR,
    /** The most severe escalation of a sink or security failure. */
    CRITICAL
}
