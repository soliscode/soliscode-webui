package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Locks the fail-closed mode-selection contract of {@link AuthService} (doc 09 security gate). */
class AuthServiceTest {

    /** The shipped default — no issuer, no dev-mode, no profile — denies every token. */
    @Test
    void defaultConfigurationIsFailClosed() {
        final AuthService auth = new AuthService(new MockEnvironment());
        assertThrows(TokenValidationException.class, () -> auth.authenticate("anything"));
    }

    /** dev-mode without the 'dev' profile (e.g. a stray env var on a staging box) refuses to start. */
    @Test
    void devModeWithoutDevProfileRefusesToStart() {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        assertThrows(IllegalStateException.class, () -> new AuthService(env));
    }

    /** dev-mode under the 'prod' profile refuses to start, so accept-all never reaches production. */
    @Test
    void devModeUnderProdProfileRefusesToStart() {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        env.setActiveProfiles("dev", "prod");
        assertThrows(IllegalStateException.class, () -> new AuthService(env));
    }

    /** dev-mode plus the 'dev' profile accepts all tokens as the synthetic dev principal. */
    @Test
    void devModeWithDevProfileAcceptsAll() throws Exception {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        env.setActiveProfiles("dev");
        final AuthPrincipal principal = new AuthService(env).authenticate("ignored");
        assertEquals("dev", principal.subject());
    }
}
