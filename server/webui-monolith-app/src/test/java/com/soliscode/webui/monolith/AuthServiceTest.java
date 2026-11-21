/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Locks the fail-closed mode-selection contract of {@link AuthService} (doc 09 security gate). */
class AuthServiceTest {

    /**
     * An auth service with no claim model configured — the shipped default, where the only claim is
     * the subject and DEV supplies none. Every case here is about MODE selection, so the claim model
     * is held constant; {@link AuthServiceDevClaimsTest} is where it varies.
     */
    private static AuthService service(final Environment env) {
        final SessionProperties session = new SessionProperties(
                SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM, Map.of(), Map.of());
        return new AuthService(env, new SessionClaims.Configured(session), session);
    }

    /** The shipped default — no issuer, no dev-mode, no profile — denies every token. */
    @Test
    void defaultConfigurationIsFailClosed() {
        final AuthService auth = service(new MockEnvironment());
        assertEquals(TokenValidationException.Reason.NOT_CONFIGURED,
                assertThrows(TokenValidationException.class, () -> auth.authenticate("anything")).reason());
    }

    /** A validating deployment refuses a blank token as MISSING before anything is fetched (ADR-0044 D1). */
    @Test
    void aBlankTokenIsMissing() {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.issuer", "https://idp.test/realms/webui");
        env.setProperty("webui.oidc.audience", "webui-api");
        env.setProperty("webui.oidc.jwks-uri", "http://127.0.0.1:1/jwks");
        final AuthService auth = service(env);
        assertEquals(TokenValidationException.Reason.MISSING,
                assertThrows(TokenValidationException.class, () -> auth.authenticate(" ")).reason());
    }

    /** dev-mode without the 'dev' profile (e.g. a stray env var on a staging box) refuses to start. */
    @Test
    void devModeWithoutDevProfileRefusesToStart() {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        assertThrows(IllegalStateException.class, () -> service(env));
    }

    /** dev-mode under the 'prod' profile refuses to start, so accept-all never reaches production. */
    @Test
    void devModeUnderProdProfileRefusesToStart() {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        env.setActiveProfiles("dev", "prod");
        assertThrows(IllegalStateException.class, () -> service(env));
    }

    /** dev-mode plus the 'dev' profile accepts all tokens as the synthetic dev principal. */
    @Test
    void devModeWithDevProfileAcceptsAll() throws Exception {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        env.setActiveProfiles("dev");
        final AuthPrincipal principal = service(env).authenticate("ignored");
        assertEquals("dev", principal.subject());
    }

    /**
     * A DEV principal carries the roles the deployment names (#203).
     *
     * <p>Empty by default, which is what it always was — and which became a problem the moment the
     * document's `requiredRoles` started gating SUBSCRIBE: a bundled app that gates a table has no dev
     * session holding the role, so the demo fails closed. That is precisely why
     * `application-demo-system.yaml` shipped its `webui.rbac.tables` block commented out, saying so.
     */
    @Test
    void aDevPrincipalCarriesTheConfiguredRoles() throws Exception {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        env.setActiveProfiles("dev");
        env.setProperty("webui.oidc.dev-roles", " system.read , extra ,,");
        assertEquals(Set.of("system.read", "extra"),
                service(env).authenticate("anything").roles(),
                "trimmed, blanks dropped — the same parse the rbac bridge uses");
    }

    /** ...and none by default, so no existing dev deployment gains a role it did not ask for. */
    @Test
    void aDevPrincipalCarriesNoRolesByDefault() throws Exception {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        env.setActiveProfiles("dev");
        assertEquals(Set.of(), service(env).authenticate("anything").roles());
    }
}
