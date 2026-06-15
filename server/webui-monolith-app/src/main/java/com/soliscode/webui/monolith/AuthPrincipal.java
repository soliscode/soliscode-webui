package com.soliscode.webui.monolith;

import java.util.Set;

/**
 * The validated identity carried by an OIDC access token (doc 09): the subject, a display username,
 * and the realm role set. Roles drive resource-level RBAC (M2 task 11).
 */
public record AuthPrincipal(String subject, String username, Set<String> roles) {

    public AuthPrincipal {
        roles = Set.copyOf(roles);
    }
}
