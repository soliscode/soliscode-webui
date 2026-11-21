/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.jwk.source.RateLimitedJWKSetSource;
import com.nimbusds.jose.jwk.source.RefreshAheadCachingJWKSetSource;
import com.nimbusds.jose.proc.SecurityContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OidcTokenValidatorTest {

    private static final String ISSUER = "https://idp.test/realms/webui";
    private static final String AUDIENCE = "webui-api";

    /** #269: the shipped JWKS chain at Nimbus's ratios, faster — a 2 s cache TTL, a 200 ms rate-limit window. */
    private static final long TIME_DIVISOR = 150;
    private static final long TTL_MILLIS = 300_000 / TIME_DIVISOR;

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
                rateLimited |= refused.getCause() instanceof RateLimitReachedException;
            }
        }
        // Without this the loop could pass on the no-key path alone and never test the rate-limited one.
        assertTrue(rateLimited, "no attempt reached the rate limiter; the second half of this mapping is untested");
    }

    // ── #269: a forged-kid flood against the shipped JWKS chain, with time divided by 150 ──

    private static OidcTokenValidator scaled(final MockOidc issuer) throws Exception {
        return new OidcTokenValidator(ISSUER, AUDIENCE, OidcTokenValidator.jwkSource(issuer.jwksUri(), TIME_DIVISOR),
                subjectOnly());
    }

    /** Two threads presenting a forged-{@code kid} token as fast as they can, counting rate-limited refusals. */
    private static final class Flood implements AutoCloseable {
        private final AtomicBoolean stop = new AtomicBoolean();
        private final AtomicInteger rateLimited = new AtomicInteger();
        private final List<Thread> attackers;

        Flood(final OidcTokenValidator target, final String forged) {
            final Runnable attack = () -> {
                while (!stop.get()) {
                    try {
                        target.validate(forged);
                    } catch (final TokenValidationException e) {
                        if (e.getCause() instanceof RateLimitReachedException) {
                            rateLimited.incrementAndGet();
                        }
                    }
                }
            };
            attackers = List.of(Thread.ofPlatform().daemon().start(attack), Thread.ofPlatform().daemon().start(attack));
        }

        int rateLimited() {
            return rateLimited.get();
        }

        @Override
        public void close() throws InterruptedException {
            stop.set(true);
            for (final Thread attacker : attackers) {
                attacker.join();
            }
        }
    }

    @Test
    void aForgedKidFloodAcrossSeveralCacheLifetimesRefusesNoValidToken() throws Exception {
        // The issue's premise: the flood spends the refetch budget, the cache then expires, and its reload
        // is rate-limited, refusing valid tokens. Measured, it does not happen: every fetch the flood wins
        // re-caches the JWKS with a fresh TTL, so the cache never expires while the budget is spent.
        final OidcTokenValidator shipped = scaled(idp);
        final String valid = idp.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon());
        shipped.validate(valid);
        int accepted = 0;
        TokenValidationException firstRefusal = null;
        int refusals = 0;
        final int flooded;
        try (MockOidc forger = new MockOidc(ISSUER, "forged-kid");
                Flood flood = new Flood(shipped, forger.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon()))) {
            final long end = System.nanoTime() + Duration.ofMillis(TTL_MILLIS * 5 / 2).toNanos();
            while (System.nanoTime() < end) {
                try {
                    shipped.validate(valid);
                    accepted++;
                } catch (final TokenValidationException e) {
                    refusals++;
                    firstRefusal = firstRefusal == null ? e : firstRefusal;
                }
            }
            flooded = flood.rateLimited();
        }
        final TokenValidationException first = firstRefusal;
        assertEquals(0, refusals, () -> "valid tokens refused during the flood; first: " + first);
        assertTrue(accepted > 0);
        // Without these the test could pass with the budget never spent, or with the cache never due.
        assertTrue(flooded > 0, "the flood never reached the rate limiter");
        assertTrue(idp.jwksFetches() > 5, "the flood won too few fetches to have outlived a cache lifetime: "
                + idp.jwksFetches());
    }

    @Test
    void duringAFloodATokenUnderAJustRotatedKeyWaitsAtMostAboutOneRateLimitWindow() throws Exception {
        // What #269 does leave: the new kid needs a refetch, and the flood holds the budget, so the token is
        // refused (key_not_found) until the next window opens — measured 50–200 ms of a 200 ms window, i.e.
        // up to 30 s at Nimbus's defaults. Bounded by the window, not by the cache's 5 min lifetime.
        final OidcTokenValidator shipped = scaled(idp);
        shipped.validate(idp.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon()));
        int refusedRounds = 0;
        try (MockOidc forger = new MockOidc(ISSUER, "forged-kid");
                Flood flood = new Flood(shipped, forger.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon()))) {
            for (int round = 0; round < 3; round++) {
                idp.rotate("rotated-" + round);
                final String underNewKey = idp.mint("u-1", "trader", List.of("trader"), AUDIENCE, soon());
                final long start = System.nanoTime();
                final long deadline = start + Duration.ofMillis(TTL_MILLIS).toNanos();
                boolean refused = false;
                while (true) {
                    try {
                        shipped.validate(underNewKey);
                        break;
                    } catch (final TokenValidationException e) {
                        assertEquals(TokenValidationException.Reason.KEY_NOT_FOUND, e.reason(), "round " + round);
                        assertTrue(System.nanoTime() < deadline, "round " + round + ": still refused after a TTL");
                        refused = true;
                    }
                }
                final long waitedMillis = Duration.ofNanos(System.nanoTime() - start).toMillis();
                assertTrue(waitedMillis < TTL_MILLIS / 2,
                        "round " + round + ": waited " + waitedMillis + " ms, beyond a few rate-limit windows");
                refusedRounds += refused ? 1 : 0;
            }
            assertTrue(flood.rateLimited() > 0, "the flood never reached the rate limiter");
        }
        // The exposure is real, not hypothetical: the flood held the budget when the new key arrived.
        assertTrue(refusedRounds > 0, "no rotation was ever refused; the window this test bounds was never open");
    }

    @Test
    void theSpelledOutChainIsNimbusDefaultChain() throws Exception {
        // The flood tests run jwkSource(uri, 150) as a stand-in for production; that holds only while
        // the production jwkSource(uri) is what JWKSourceBuilder.build() makes. Walk both chains' public getters.
        // Unverified here: the refresh-ahead time, which Nimbus does not expose.
        try (var shipped = (JWKSetBasedJWKSource<SecurityContext>) OidcTokenValidator.jwkSource(idp.jwksUri());
                var nimbus = (JWKSetBasedJWKSource<SecurityContext>) JWKSourceBuilder.create(idp.jwksUri()).build()) {
            final var shippedCache = (RefreshAheadCachingJWKSetSource<SecurityContext>) shipped.getJWKSetSource();
            final var nimbusCache = (RefreshAheadCachingJWKSetSource<SecurityContext>) nimbus.getJWKSetSource();
            assertEquals(nimbusCache.getTimeToLive(), shippedCache.getTimeToLive());
            assertEquals(nimbusCache.getCacheRefreshTimeout(), shippedCache.getCacheRefreshTimeout());
            assertNull(shippedCache.getScheduledExecutorService());
            assertNull(nimbusCache.getScheduledExecutorService());
            final var shippedLimit = (RateLimitedJWKSetSource<SecurityContext>) shippedCache.getSource();
            final var nimbusLimit = (RateLimitedJWKSetSource<SecurityContext>) nimbusCache.getSource();
            assertEquals(nimbusLimit.getMinTimeInterval(), shippedLimit.getMinTimeInterval());
            assertEquals(nimbusLimit.getSource().getClass(), shippedLimit.getSource().getClass());
        }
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

    /**
     * The JWKS is fetched over TLS, or in the clear from loopback only. Each loopback spelling, and each
     * refusal, is named in its own assertion: a host that merely looks local is not loopback.
     */
    @Test
    void theJwksIsFetchedOverTlsOrFromLoopbackOnly() throws Exception {
        for (final String allowed : List.of("https://idp.test/certs", "http://localhost:1/certs",
                "http://LocalHost:1/certs", "http://127.0.0.1:1/certs", "http://[::1]:1/certs")) {
            try (var source = (JWKSetBasedJWKSource<SecurityContext>) OidcTokenValidator.jwkSource(
                    URI.create(allowed).toURL())) {
                assertNotNull(source.getJWKSetSource(), allowed);
            }
        }
        for (final String refused : List.of("http://idp.test/certs", "http://127.0.0.2:1/certs",
                "http://[0:0:0:0:0:0:0:1]:1/certs", "ftp://localhost.test/certs")) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> OidcTokenValidator.jwkSource(URI.create(refused).toURL()), refused);
            assertEquals("JWKS URI must use https: " + refused, e.getMessage());
        }
    }
}
