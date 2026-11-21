/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What DEV mode's synthetic principal supplies for a declared claim (#197).
 *
 * <p>This exists because without it a bundled document declaring a `principal` param publishes
 * perfectly in dev and then refuses every subscribe — the dev principal carries no claims at all, so
 * the demo is a panel that renders nothing with the reason visible only in the browser. That is the
 * #189 / #150 shape: a declaration nothing exercises.
 */
final class AuthServiceDevClaimsTest {

    private static MockEnvironment devMode() {
        final MockEnvironment env = new MockEnvironment();
        env.setProperty("webui.oidc.dev-mode", "true");
        env.setActiveProfiles("dev");
        return env;
    }

    private static AuthService service(final Map<String, String> declared,
            final Map<String, String> devValues) {
        final SessionProperties session = new SessionProperties(
                SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM, declared, devValues);
        return new AuthService(devMode(), new SessionClaims.Configured(session), session);
    }

    @Test
    void devSuppliesTheConfiguredClaimValues() throws Exception {
        final AuthPrincipal principal = service(
                Map.of("desk", "string", "book", "int64"),
                Map.of("desk", "EQ1", "book", "7")).authenticate("ignored");

        assertEquals("EQ1", principal.claims().valueFor("desk"),
                "a dev deployment names the desk its accept-all principal sits on");
        assertEquals(7L, principal.claims().valueFor("book"),
                "and a properties-file string is COERCED to the declared type — an int64 claim must "
                        + "arrive as a long, or it would fail the kind check it is declared for");
    }

    @Test
    void devStillSuppliesTheSubjectClaim() throws Exception {
        // The regression this guards: the subject's value is the principal's subject whatever name it
        // travels under, so it is not a dev-claims entry. Omitting it would refuse every
        // subject-named principal param in dev — the one shape that worked before #197.
        final AuthPrincipal principal = service(Map.of("desk", "string"), Map.of()).authenticate("t");

        assertEquals("dev", principal.claims().valueFor("subject"),
                "the subject claim must be supplied in dev without being configured");
        assertNull(principal.claims().valueFor("desk"),
                "...and a declared claim with no dev value stays absent, so the refusal names it");
    }

    @Test
    void aDevValueForAnUndeclaredClaimRefusesToStart() {
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service(Map.of(), Map.of("desk", "EQ1")));

        assertTrue(e.getMessage().contains("webui.session.dev-claims.desk"), e.getMessage());
        assertTrue(e.getMessage().contains("webui.session.claims.desk"),
                "the message must name the declaration it is missing: " + e.getMessage());
    }

    @Test
    void aDevValueThatIsNotValidForItsDeclaredTypeRefusesToStart() {
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service(Map.of("book", "int64"), Map.of("book", "not-a-number")));

        assertTrue(e.getMessage().contains("webui.session.dev-claims.book"), e.getMessage());
        assertTrue(e.getMessage().contains("int64"), e.getMessage());
    }

    @Test
    void aDevValueForTheSubjectClaimRefusesToStart() {
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service(Map.of(), Map.of("subject", "someone-else")));

        assertTrue(e.getMessage().contains("subject"), e.getMessage());
    }

    @Test
    void noDevClaimsIsTheShippedDefaultAndSuppliesOnlyTheSubject() throws Exception {
        final AuthPrincipal principal = service(Map.of(), Map.of()).authenticate("ignored");

        assertEquals(Map.of("subject", "dev"), principal.claims().byClaim(),
                "a deployment that configures nothing gets exactly what it got before #197");
    }
}
