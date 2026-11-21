/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Set;

/**
 * The validated identity carried by an OIDC access token (doc 09): the subject, a display username,
 * the realm role set, and the scalar claims this session can supply. Roles drive resource-level RBAC
 * (M2 task 11); claims drive `principal`-provenance scope params (#197, ADR-0035 §6).
 *
 * <p>Claims live here because this is already the per-token identity that both authentication paths
 * produce and that session creation and resume both carry — the exact path an injected scope value
 * has to travel. They are a {@link SessionClaimValues} rather than a bare map so the scalar-only
 * invariant and the "what counts as changed" rule have one home instead of being re-derived at each
 * reader.
 *
 * @param subject  the token's {@code sub}: the stable identity sessions, audiences and settings key on
 * @param username a display name: {@code preferred_username} when the token carries one, else the subject
 * @param roles    the session's roles (its token's realm roles, {@code realm_access.roles}, or DEV mode's
 *                 configured {@code webui.oidc.dev-roles}); copied, so it must not be null
 * @param claims   the declared claims this token supplies, as scalars of their declared type
 */
public record AuthPrincipal(String subject, String username, Set<String> roles,
        SessionClaimValues claims) {

    /** Copies {@code roles} immutably. */
    public AuthPrincipal {
        roles = Set.copyOf(roles);
    }
}
