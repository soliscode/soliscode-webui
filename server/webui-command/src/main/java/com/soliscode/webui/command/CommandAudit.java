/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.util.UUID;

import com.soliscode.webui.common.field.FieldMap;

/**
 * Security-critical audit of command submissions (command-router.md §Audit hook; repository-and-audit.md).
 * {@link #captureSubmission} is synchronous and must return only once the event is durably recorded, has
 * been handed to the bounded degraded (asynchronous) path, or has been observably dropped (with a
 * metric/alarm) — so the router can gate ACK on durability without knowing the audit internals.
 * {@link #recordOutcome} appends the terminal outcome asynchronously. A silent no-op is not acceptable.
 */
public interface CommandAudit {

    /** The disposition of a synchronous submission capture (drives whether ACK may proceed). */
    enum Disposition {
        /** The submission event is durably recorded; ACK may proceed. */
        DURABLE,
        /**
         * The synchronous durable write failed and the event was handed to the asynchronous write path
         * instead; ACK still proceeds. The event is not yet durable: that path may still lose it (a full
         * buffer, a failing sink), but only observably, as a counted drop.
         */
        DEGRADED,
        /**
         * The event could not be recorded at all (observably, with a metric/alarm); the router must not ACK,
         * and terminates the command with an unknown outcome instead.
         */
        DROPPED
    }

    /**
     * The submission event; params are already redacted of sensitive fields by the router. {@code groupId}
     * (1.11, #67) is the bulk fan-out's shared correlation id, or blank for an ordinary single command — a
     * durable sink groups the N rows of one user action by it.
     *
     * @param sessionId the submitting session
     * @param sourceIp the submitting socket's source address (ADR-0053), or empty
     * @param userId the authenticated user behind the session
     * @param appId the application the submitting session is bound to
     * @param commandId the submitted command id, as sent by the client (it may name no known command)
     * @param routeId the router-generated id that joins this submission to its {@link Outcome}; a duplicate or
     *     an immediately rejected submission gets its own fresh id
     * @param redactedParams the submitted parameters with the command's sensitive params removed (empty when
     *     the command is unknown)
     * @param groupId the bulk fan-out's correlation id, or blank for an ungrouped command
     */
    record Submission(String sessionId, String sourceIp, String userId, String appId, String commandId,
            UUID routeId, FieldMap redactedParams, String groupId) {
    }

    /**
     * A terminal outcome appended after the command completes.
     *
     * @param routeId the {@link Submission#routeId} of the submission this outcome closes
     * @param result the outcome tag the router writes: {@code RESULT}, {@code REJECT:<code>}, {@code TIMEOUT}
     *     or {@code AUDIT_DROPPED}; for a duplicate submission, {@code DUPLICATE_RESENT},
     *     {@code DUPLICATE_IN_FLIGHT}, or {@code REJECT:PROTOCOL_VIOLATION} when it reuses the correlation
     *     with a different command or parameters
     */
    record Outcome(UUID routeId, String result) {
    }

    /**
     * Records a submission synchronously: returns only once the event is durably recorded, handed to the
     * degraded asynchronous path, or observably dropped. For a routed command the router treats a throw as
     * {@link Disposition#DROPPED}; for a rejected or duplicate submission the throw propagates out of
     * {@link CommandRouter#submit}.
     *
     * @param submission the submission event, with sensitive params already redacted
     * @return how the event was recorded, which decides whether the router may ACK the command
     */
    Disposition captureSubmission(Submission submission);

    /**
     * Appends a command's terminal outcome; may complete asynchronously.
     *
     * @param outcome the outcome, joined to its submission by route id
     */
    void recordOutcome(Outcome outcome);
}
