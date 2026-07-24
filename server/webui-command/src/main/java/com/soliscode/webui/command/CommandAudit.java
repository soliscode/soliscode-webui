package com.soliscode.webui.command;

import java.util.UUID;

import com.soliscode.webui.common.field.FieldMap;

/**
 * Security-critical audit of command submissions (command-router.md §Audit hook; repository-and-audit.md).
 * {@link #captureSubmission} is synchronous and must return only once the event is durably recorded, has
 * been accepted into the bounded degraded buffer, or has been observably dropped (with a metric/alarm) —
 * so the router can gate ACK on durability without knowing the audit internals. {@link #recordOutcome}
 * appends the terminal outcome asynchronously. A silent no-op is not acceptable.
 */
public interface CommandAudit {

    /** The disposition of a synchronous submission capture (drives whether ACK may proceed). */
    enum Disposition { DURABLE, DEGRADED, DROPPED }

    /**
     * The submission event; params are already redacted of sensitive fields by the router. {@code groupId}
     * (1.11, #67) is the bulk fan-out's shared correlation id, or blank for an ordinary single command — a
     * durable sink groups the N rows of one user action by it.
     */
    record Submission(String sessionId, String userId, String appId, String commandId, UUID routeId,
            FieldMap redactedParams, String groupId) {
    }

    /** A terminal outcome appended after the command completes. */
    record Outcome(UUID routeId, String result) {
    }

    Disposition captureSubmission(Submission submission);

    void recordOutcome(Outcome outcome);
}
