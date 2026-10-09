package com.soliscode.webui.monolith;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OidcTokenValidatorTest {

    private static final String ISSUER = "https://idp.test/realms/webui";
    private static final String AUDIENCE = "webui-api";

    private MockOidc idp;
    private OidcTokenValidator validator;


    /**
     * The shipped claim model: only the subject. These cases are about token VALIDATION, so the claim
     * model is held at its default; {@link OidcTokenClaimsTest} is where it varies.
     */
    private static SessionClaims subjectOnly() {
        return new SessionClaims.SubjectOnly(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM);
    }

    @BeforeEach
    void setUp() throws Exception {
        idp = new MockOidc(ISSUER);
        validator = new OidcTokenValidator(ISSUER, AUDIENCE, idp.jwksUri(), subjectOnly());
    }

    @AfterEach
    void tearDown() {
        idp.close();
    }

    private Instant soon() {
        return Instant.now().plus(Duration.ofMinutes(5));
    }

    @Test
    void acceptsAValidTokenAndExtractsIdentityAndRoles() throws Exception {
        final String token = idp.mint("u-1", "trader", List.of("trader", "viewer"), AUDIENCE, soon());
        final AuthPrincipal principal = validator.validate(token);
        assertEquals("u-1", principal.subject());
        assertEquals("trader", principal.username());
        assertEquals(Set.of("trader", "viewer"), principal.roles());
    }

    @Test
    void rejectsAnExpiredToken() throws Exception {
        final String token = idp.mint("u-1", "trader", List.of("trader"), AUDIENCE,
                Instant.now().minus(Duration.ofMinutes(1)));
        assertThrows(TokenValidationException.class, () -> validator.validate(token));
    }

    @Test
    void rejectsAWrongIssuer() throws Exception {
        try (MockOidc other = new MockOidc("https://evil.test/realms/webui")) {
            final OidcTokenValidator strict = new OidcTokenValidator(ISSUER, AUDIENCE, other.jwksUri(), subjectOnly());
            final String token = other.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon());
            assertThrows(TokenValidationException.class, () -> strict.validate(token));
        }
    }

    @Test
    void rejectsAWrongOrMissingAudience() throws Exception {
        final String wrongAud = idp.mint("u-1", "trader", List.of("trader"), "some-other-api", soon());
        assertThrows(TokenValidationException.class, () -> validator.validate(wrongAud));
        final String noAud = idp.mint("u-1", "trader", List.of("trader"), null, soon());
        assertThrows(TokenValidationException.class, () -> validator.validate(noAud));
    }

    @Test
    void rejectsATokenSignedByAnUnknownKey() throws Exception {
        try (MockOidc forger = new MockOidc(ISSUER)) {
            final String token = forger.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon());
            assertThrows(TokenValidationException.class, () -> validator.validate(token));
        }
    }

    @Test
    void rejectsUnsignedAndSymmetricallySignedTokens() throws Exception {
        // alg:none and HS256 (key-confusion) — neither has an RS256/JWKS verifier path.
        assertThrows(TokenValidationException.class,
                () -> validator.validate(idp.mintUnsigned("u-1", AUDIENCE, soon())));
        final byte[] secret = "01234567890123456789012345678901".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThrows(TokenValidationException.class,
                () -> validator.validate(idp.mintHs256("u-1", AUDIENCE, soon(), secret)));
    }

    @Test
    void toleratesATokenWithNoRoles() throws Exception {
        final String token = idp.mint("u-2", "viewer", List.of(), AUDIENCE, soon());
        final AuthPrincipal principal = validator.validate(token);
        assertEquals("u-2", principal.subject());
        assertTrue(principal.roles().isEmpty());
    }

    @Test
    void rejectsACleartextJwksUriOutsideLoopback() {
        assertThrows(IllegalArgumentException.class,
                () -> new OidcTokenValidator(ISSUER, AUDIENCE, java.net.URI.create(
                        "http://idp.test/realms/webui/certs").toURL(), subjectOnly()));
    }
}
