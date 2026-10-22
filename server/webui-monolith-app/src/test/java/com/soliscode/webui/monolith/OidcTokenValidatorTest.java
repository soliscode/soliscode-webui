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

    // ── ADR-0044 D1: every refusal has a fixed reason, pinned here by REAL tokens, not by the table ──

    private TokenValidationException.Reason reasonFor(final String token) {
        return assertThrows(TokenValidationException.class, () -> validator.validate(token)).reason();
    }

    private static String b64(final String json) {
        return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void notAJwtIsMalformed() {
        assertEquals(TokenValidationException.Reason.MALFORMED, reasonFor("not-a-jwt"));
    }

    @Test
    void aPayloadThatIsNotJsonIsMalformedNotClaimsRejected() {
        // Nimbus wraps this ParseException in a BadJWTException BEFORE the signature is checked, so a
        // type-only mapping would call it CLAIMS_REJECTED — which must mean "signed by the IdP".
        final String token = b64("{\"alg\":\"RS256\",\"kid\":\"mock-key\"}") + "." + b64("not json") + "." + b64("sig");
        assertEquals(TokenValidationException.Reason.MALFORMED, reasonFor(token));
    }

    @Test
    void unsignedSymmetricAndDisallowedTypeAreHeaderRejections() throws Exception {
        assertEquals(TokenValidationException.Reason.HEADER_REJECTED,
                reasonFor(idp.mintUnsigned("u-1", AUDIENCE, soon())));
        final byte[] secret = "01234567890123456789012345678901".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(TokenValidationException.Reason.HEADER_REJECTED,
                reasonFor(idp.mintHs256("u-1", AUDIENCE, soon(), secret)));
        assertEquals(TokenValidationException.Reason.HEADER_REJECTED,
                reasonFor(idp.mintWithType("u-1", AUDIENCE, soon(), "x-not-a-jwt")));
    }

    @Test
    void aKidTheJwksDoesNotHaveIsKeyNotFoundEvenWhenTheRefetchIsRateLimited() throws Exception {
        // A running server's JWKS cache is warm, so warm it. Then each miss forces a refetch, Nimbus
        // allows two per 30 s, and from the second forged attempt the refetch is refused with
        // RateLimitReachedException (measured: attempts 1..n). Both outcomes are the same fact — no key —
        // and must not read as VALIDATOR_ERROR, the IdP's signal, which an attacker must not raise.
        validator.validate(idp.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon()));
        boolean rateLimited = false;
        try (MockOidc forger = new MockOidc(ISSUER, "forged-kid")) {
            for (int i = 0; i < 4; i++) {
                final TokenValidationException refused = assertThrows(TokenValidationException.class,
                        () -> validator.validate(forger.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon())));
                assertEquals(TokenValidationException.Reason.KEY_NOT_FOUND, refused.reason(), "attempt " + i);
                rateLimited |= refused.getCause() instanceof com.nimbusds.jose.jwk.source.RateLimitReachedException;
            }
        }
        // Without this the loop could pass on the no-key path alone and never test the rate-limited one.
        assertTrue(rateLimited, "no attempt reached the rate limiter; the second half of this mapping is untested");
    }

    @Test
    void aKnownKidWithABadSignatureIsSignatureRejected() throws Exception {
        try (MockOidc forger = new MockOidc(ISSUER)) {   // same kid "mock-key", a different key
            assertEquals(TokenValidationException.Reason.SIGNATURE_REJECTED,
                    reasonFor(forger.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon())));
        }
    }

    @Test
    void genuinelySignedFailuresAreExpiredOrClaimsRejected() throws Exception {
        assertEquals(TokenValidationException.Reason.EXPIRED, reasonFor(
                idp.mint("u-1", "trader", List.of("trader"), AUDIENCE, Instant.now().minus(Duration.ofMinutes(1)))));
        assertEquals(TokenValidationException.Reason.CLAIMS_REJECTED,
                reasonFor(idp.mint("u-1", "trader", List.of("trader"), "some-other-api", soon())));
    }

    @Test
    void anUnreachableJwksIsAValidatorError() throws Exception {
        final MockOidc gone = new MockOidc(ISSUER);
        final OidcTokenValidator stranded = new OidcTokenValidator(ISSUER, AUDIENCE, gone.jwksUri(), subjectOnly());
        final String token = gone.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon());
        gone.close();
        assertEquals(TokenValidationException.Reason.VALIDATOR_ERROR,
                assertThrows(TokenValidationException.class, () -> stranded.validate(token)).reason());
    }

    @Test
    void anythingUnforeseenIsAValidatorErrorSoTheMappingIsTotal() {
        assertEquals(TokenValidationException.Reason.VALIDATOR_ERROR,
                OidcTokenValidator.reasonOf(new IllegalStateException("surprise")));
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
