package com.soliscode.webui.command;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The immutable per-submission session context (command-router.md): identity, the caller's role snapshot
 * (carried in to avoid a lookup race with token refresh), trace propagation, and the
 * {@link CommandOutbound} sink. RBAC is empty-or-intersection: a command with no required roles is open;
 * otherwise the caller needs at least one matching role.
 */
public record CommandContext(String sessionId, String userId, String appId, Set<String> roles,
        Map<String, String> traceContext, CommandOutbound outbound) {

    public CommandContext {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(appId, "appId");
        Objects.requireNonNull(outbound, "outbound");
        roles = Set.copyOf(Objects.requireNonNull(roles, "roles"));
        traceContext = Map.copyOf(Objects.requireNonNull(traceContext, "traceContext"));
    }
}
