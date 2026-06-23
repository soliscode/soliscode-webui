package com.soliscode.webui.repository;

/**
 * Severity of an audit event (repository-and-audit.md / doc 10). Server-assigned at enrichment — most
 * user actions are {@link #INFO}; command rejects/timeouts and authorization denials are {@link
 * #WARNING}; sink/security failures escalate to {@link #ERROR}/{@link #CRITICAL}.
 */
public enum AuditSeverity {
    INFO,
    WARNING,
    ERROR,
    CRITICAL
}
