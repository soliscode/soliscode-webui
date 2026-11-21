/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The immutable per-submission session context (command-router.md): identity, the caller's role snapshot
 * (carried in to avoid a lookup race with token refresh), trace propagation, and the
 * {@link CommandOutbound} sink. RBAC is empty-or-intersection: a command with no required roles is open;
 * otherwise the caller needs at least one matching role.
 *
 * @param sessionId the submitting session; also the scope of correlation idempotency and the in-flight limit
 * @param sourceIp the source address of the socket the command arrived on, for its audit row (ADR-0053);
 *     empty when there is none
 * @param userId the authenticated user behind the session
 * @param appId the application the session is bound to
 * @param roles the caller's roles, snapshotted at submission, checked against a command's required roles
 * @param traceContext the trace-propagation headers forwarded to the adapter with the command
 * @param outbound where the command's lifecycle events are delivered
 */
public record CommandContext(String sessionId, String sourceIp, String userId, String appId, Set<String> roles,
        Map<String, String> traceContext, CommandOutbound outbound) {

    /**
     * Rejects a null component and copies {@code roles} and {@code traceContext} immutably.
     *
     * @param sessionId the submitting session
     * @param sourceIp the submitting socket's source address
     * @param userId the authenticated user
     * @param appId the session's application
     * @param roles the caller's role snapshot
     * @param traceContext the trace-propagation headers
     * @param outbound the session-facing event sink
     * @throws NullPointerException if any component is null, or {@code roles} or {@code traceContext}
     *     holds a null
     */
    public CommandContext {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(sourceIp, "sourceIp");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(appId, "appId");
        Objects.requireNonNull(outbound, "outbound");
        roles = Set.copyOf(Objects.requireNonNull(roles, "roles"));
        traceContext = Map.copyOf(Objects.requireNonNull(traceContext, "traceContext"));
    }
}
