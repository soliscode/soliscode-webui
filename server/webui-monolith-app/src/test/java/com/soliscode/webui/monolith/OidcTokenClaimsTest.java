/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Which claims a real token hands to a session, and which it does not (#197).
 *
 * <p>Token-level rather than unit-level on purpose: the thing under test is what a JWT library hands
 * back for each JSON shape, and asserting that against a hand-built map would be asserting my own
 * assumption. Nimbus gives a {@code List} for an array and a {@code Map} for an object — the roles
 * extractor already depends on the first — and those are exactly the shapes that must not become a
 * scope value.
 */
final class OidcTokenClaimsTest {

    private static final String ISSUER = "https://idp.test/realms/webui";
    private static final String AUDIENCE = "webui";

    private MockOidc idp;

    private static Instant soon() {
        return Instant.now().plusSeconds(300);
    }

    /** A deployment that declares a string `desk` and an int64 `book`. */
    private static SessionClaims declaring() {
        return new SessionClaims.Configured(new SessionProperties(
                SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM,
                Map.of("desk", "string", "book", "int64"), Map.of()));
    }

    private AuthPrincipal authenticate(final Map<String, Object> claims) throws Exception {
        final OidcTokenValidator validator =
                new OidcTokenValidator(ISSUER, AUDIENCE, idp.jwksUri(), declaring());
        return validator.validate(
                idp.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon(), claims));
    }

    @BeforeEach
    void startIdp() throws Exception {
        idp = new MockOidc(ISSUER);
    }

    @AfterEach
    void stopIdp() {
        idp.close();
    }

    @Test
    void aScalarClaimOfTheDeclaredKindReachesTheSession() throws Exception {
        final AuthPrincipal principal = authenticate(Map.of("desk", "EQ1", "book", 7));

        assertEquals("EQ1", principal.claims().valueFor("desk"),
                "a string claim declared string must reach the session — this is the whole feature");
        assertEquals(7L, ((Number) principal.claims().valueFor("book")).longValue(),
                "and an integral claim declared int64");
    }

    @Test
    void theSubjectIsStillSuppliedUnderItsConfiguredName() throws Exception {
        final AuthPrincipal principal = authenticate(Map.of());

        assertEquals("u-1", principal.claims().valueFor("subject"),
                "the subject remains a claim the session supplies, under its configured name");
        assertEquals("u-1", principal.subject(), "and the record's own component is unchanged");
    }

    @Test
    void anArrayClaimIsNotSupplied() throws Exception {
        // The common Keycloak multi-value shape, and the #197 defect one layer up: coerce's `default`
        // would make this the non-null string "[EQ1, EQ2]", which passes every downstream null check
        // and scopes the subscription by a desk nobody is on.
        final AuthPrincipal principal = authenticate(Map.of("desk", List.of("EQ1", "EQ2")));

        assertNull(principal.claims().valueFor("desk"),
                "an array claim must be ABSENT, so the inject site refuses by naming the param");
    }

    @Test
    void anObjectClaimIsNotSupplied() throws Exception {
        final AuthPrincipal principal = authenticate(Map.of("desk", Map.of("primary", "EQ1")));

        assertNull(principal.claims().valueFor("desk"), "a nested object claim must be absent");
    }

    @Test
    void aScalarOfTheWrongKindIsNotSupplied() throws Exception {
        // `desk` is declared string. A number is a scalar, so a filter that closed only arrays and
        // objects would let String.valueOf make this "42" — the config map's entire purpose bypassed
        // in the one case it exists to pin.
        final AuthPrincipal principal = authenticate(Map.of("desk", 42, "book", "not-a-number"));

        assertNull(principal.claims().valueFor("desk"),
                "a numeric claim must not satisfy a string declaration");
        assertNull(principal.claims().valueFor("book"),
                "...nor a textual claim an int64 declaration");
    }

    @Test
    void anUndeclaredClaimIsIgnoredEvenWhenThePresentTokenCarriesIt() throws Exception {
        final AuthPrincipal principal = authenticate(Map.of("region", "EMEA"));

        assertNull(principal.claims().valueFor("region"),
                "a claim no deployment declared must not become a scope value — the publish gate "
                        + "already refuses a param naming it, and the two must agree");
    }
}
