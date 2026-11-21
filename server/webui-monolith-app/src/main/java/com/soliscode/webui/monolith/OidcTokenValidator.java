/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URL;
import java.security.Key;
import java.text.ParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.BadJWSException;
import com.nimbusds.jose.proc.JWSKeySelector;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.BadJWTException;
import com.nimbusds.jwt.proc.ConfigurableJWTProcessor;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.nimbusds.jwt.proc.ExpiredJWTException;

/**
 * Validates an OIDC access token (doc 09 §Authentication): RS256 signature against the issuer's
 * JWKS (cached, key-rotation aware), exact-match {@code iss}, {@code exp}, and required claims;
 * then extracts the subject, username, and realm roles. The framework never stores credentials —
 * it only verifies tokens minted by the IdP (Keycloak in reference; any OIDC provider via config).
 *
 * <p>Thread-safe and reusable (the nimbus processor + JWKS source cache are concurrent).
 */
public final class OidcTokenValidator {

    private static final Logger LOG = LoggerFactory.getLogger(OidcTokenValidator.class);

    private final ConfigurableJWTProcessor<SecurityContext> processor;

    /** Which claims to pull from a token, and the type each must arrive as (#197). */
    private final SessionClaims sessionClaims;

    /**
     * Builds a validator for one issuer, with an RS256-only key selector over the issuer's JWKS.
     *
     * @param issuer     the exact {@code iss} a token must carry
     * @param audience   the audience the token's {@code aud} must include
     * @param jwkSetUri  the issuer's JWKS endpoint; must be https unless it is loopback
     * @param claimModel which claims to extract from a token, and the type each must arrive as
     * @throws IllegalArgumentException if {@code jwkSetUri} is neither https nor a loopback host
     */
    public OidcTokenValidator(final String issuer, final String audience, final URL jwkSetUri,
            final SessionClaims claimModel) {
        this(issuer, audience, jwkSource(jwkSetUri), claimModel);
    }

    /** Over a given key source: {@link #jwkSource} with its time scaled down, for the JWKS-flood tests (#269). */
    OidcTokenValidator(final String issuer, final String audience, final JWKSource<SecurityContext> jwkSource,
            final SessionClaims claimModel) {
        this.sessionClaims = claimModel;
        // RS256-only key selector: the processor gives no verifier path to HS* tokens (key
        // confusion) and rejects unsigned/plain JWTs (alg:none).
        final JWSKeySelector<SecurityContext> keySelector =
                new ClassifyingKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, jwkSource));
        final ConfigurableJWTProcessor<SecurityContext> jwtProcessor = new DefaultJWTProcessor<>();
        jwtProcessor.setJWSKeySelector(keySelector);
        // Verify audience (this resource), exact-match the issuer, and require sub + exp + aud
        // (DefaultJWTClaimsVerifier enforces exp/nbf itself, with default clock skew).
        jwtProcessor.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<SecurityContext>(
                audience,
                new JWTClaimsSet.Builder().issuer(issuer).build(),
                Set.of("sub", "exp", "aud")));
        this.processor = jwtProcessor;
    }

    /** The JWKS chain production runs: {@link #jwkSource(URL, long)} at real time. */
    static JWKSource<SecurityContext> jwkSource(final URL jwkSetUri) {
        return jwkSource(jwkSetUri, 1);
    }

    /**
     * Nimbus's default JWKS chain — a 5 min cache, a refresh 30 s ahead of expiry, and at most two
     * fetches per 30 s — spelled out so that a test can run this same chain with its intervals divided
     * by {@code timeDivisor}; production passes 1. The wait for another thread's refresh is floored at
     * the fetch's own HTTP timeouts, which are not scaled: production waits 15 s for a fetch whose
     * connect and read timeouts sum to 1 s, and a scaled chain must keep a waiter outlasting any fetch,
     * or a descheduled fetch reads as an unreachable IdP.
     *
     * <p>A forged-{@code kid} flood cannot starve a token under a cached key (#269, measured by
     * {@code OidcTokenValidatorTest}). The rate limiter spends its budget only on a fetch, and while the
     * IdP answers, every fetch re-caches the JWKS with a fresh time-to-live, so the flood keeps the cache
     * fresh and it never expires while the budget is spent. What remains: during a flood, a token signed
     * with a key the IdP has only just rotated in waits up to one rate-limit window for the refetch
     * that finds it (ADR-0044, {@code key_not_found}).
     */
    static JWKSource<SecurityContext> jwkSource(final URL jwkSetUri, final long timeDivisor) {
        requireSecureJwks(jwkSetUri);
        return JWKSourceBuilder.create(jwkSetUri)
                .cache(JWKSourceBuilder.DEFAULT_CACHE_TIME_TO_LIVE / timeDivisor,
                        Math.max(JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT / timeDivisor,
                                JWKSourceBuilder.DEFAULT_HTTP_CONNECT_TIMEOUT
                                        + JWKSourceBuilder.DEFAULT_HTTP_READ_TIMEOUT))
                .refreshAheadCache(JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME / timeDivisor, false)
                .rateLimited(JWKSourceBuilder.DEFAULT_RATE_LIMIT_MIN_INTERVAL / timeDivisor)
                .build();
    }

    /**
     * The JWKS must be fetched over TLS in production; only loopback is allowed in the clear (tests). An
     * IPv6 host is compared bracketed, because {@link URL#getHost} always returns it so.
     */
    private static void requireSecureJwks(final URL jwkSetUri) {
        final String host = jwkSetUri.getHost();
        final boolean loopback = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (!"https".equalsIgnoreCase(jwkSetUri.getProtocol()) && !loopback) {
            throw new IllegalArgumentException("JWKS URI must use https: " + jwkSetUri);
        }
    }

    /**
     * Validates {@code token} and returns its identity, or throws if it is not trustworthy.
     *
     * @param token the compact-serialized JWT access token
     * @return the token's subject, username ({@code preferred_username}, else the subject), realm roles and
     *         declared claims
     * @throws TokenValidationException if the token fails any check; its {@link TokenValidationException.Reason}
     *                                  classifies the failure
     */
    public AuthPrincipal validate(final String token) throws TokenValidationException {
        final JWTClaimsSet claims;
        try {
            claims = processor.process(token, null);
        } catch (final Exception e) {
            throw new TokenValidationException("token rejected: " + e.getMessage(), e, reasonOf(e));
        }
        return new AuthPrincipal(claims.getSubject(), username(claims), roles(claims),
                scopeClaims(claims));
    }

    /**
     * The declared claims this token can supply, as scalars of their declared type (#197).
     *
     * <p>{@code getClaim} hands back whatever the JSON held — a string, a boxed number, a boolean, a
     * {@code List} for an array, a {@code Map} for an object. Only a scalar of the matching declared
     * kind survives {@link SessionClaimValues#from}; everything else is ABSENT rather than coerced,
     * and a present-but-unusable claim is WARNED about here because it is a configuration problem
     * whose only other symptom is a subscription that refuses with the reason visible solely to the
     * browser. {@code realm_access} proves the carrier matters: roles already depend on a JSON array
     * arriving as a {@code List}.
     */
    private SessionClaimValues scopeClaims(final JWTClaimsSet claims) {
        final String subjectName = sessionClaims.subjectClaim();
        return SessionClaimValues.from(sessionClaims.declared(),
                name -> subjectName.equals(name) ? claims.getSubject() : claims.getClaim(name),
                (claim, raw) -> LOG.warn("claim '{}' is declared as {} but this token carries a {} "
                        + "— ignoring it, so any principal param naming it will be refused",
                        claim, sessionClaims.typeFor(claim).orElse("?"),
                        raw.getClass().getSimpleName()));
    }

    /**
     * The fixed reason for a Nimbus failure, by TYPE, most specific first because the types nest
     * (ADR-0044 D1). Total: anything unforeseen is {@code VALIDATOR_ERROR}.
     */
    static TokenValidationException.Reason reasonOf(final Exception e) {
        if (e instanceof ParseException
                || (e instanceof BadJWTException && e.getCause() instanceof ParseException)) {
            // The second: a payload that is not JSON, which Nimbus wraps BEFORE the signature check —
            // without this it would read as CLAIMS_REJECTED, which must mean "signed by the IdP".
            return TokenValidationException.Reason.MALFORMED;
        }
        if (e instanceof ExpiredJWTException) {
            return TokenValidationException.Reason.EXPIRED;
        }
        if (e instanceof BadJWTException) {
            return TokenValidationException.Reason.CLAIMS_REJECTED;
        }
        if (e instanceof BadJWSException) {
            return TokenValidationException.Reason.SIGNATURE_REJECTED;
        }
        if (e instanceof BadJOSEException) {
            return TokenValidationException.Reason.HEADER_REJECTED;
        }
        if (e instanceof NoMatchingKeyException || e instanceof RateLimitReachedException) {
            return TokenValidationException.Reason.KEY_NOT_FOUND;
        }
        return TokenValidationException.Reason.VALIDATOR_ERROR;
    }

    /**
     * Tells "no key for this {@code kid}" from "algorithm not allowed", which Nimbus reports as the
     * same {@code BadJOSEException} (ADR-0044 D1). A disallowed algorithm still returns no key, so it
     * stays a header rejection; an allowed one that finds no key throws {@link NoMatchingKeyException}.
     * Every token that was refused before is refused now — only the reason is new.
     */
    private record ClassifyingKeySelector(JWSVerificationKeySelector<SecurityContext> delegate)
            implements JWSKeySelector<SecurityContext> {
        @Override
        public List<? extends Key> selectJWSKeys(final JWSHeader header, final SecurityContext context)
                throws KeySourceException {
            if (!delegate.isAllowed(header.getAlgorithm())) {
                return List.of();
            }
            final List<Key> keys = delegate.selectJWSKeys(header, context);
            if (keys.isEmpty()) {
                throw new NoMatchingKeyException();
            }
            return keys;
        }
    }

    /** No JWKS key matches an allowed token's header — a forged {@code kid}, or keys not yet fetched. */
    static final class NoMatchingKeyException extends KeySourceException {
        private static final long serialVersionUID = 1L;

        NoMatchingKeyException() {
            super("no JWKS key matches the token's header");
        }
    }

    private static String username(final JWTClaimsSet claims) {
        try {
            final String preferred = claims.getStringClaim("preferred_username");
            return preferred != null ? preferred : claims.getSubject();
        } catch (final java.text.ParseException e) {
            return claims.getSubject();
        }
    }

    private static Set<String> roles(final JWTClaimsSet claims) {
        // Keycloak puts realm roles at realm_access.roles (claim path configurable per provider).
        final Object realmAccess = claims.getClaim("realm_access");
        if (!(realmAccess instanceof final java.util.Map<?, ?> map)) {
            return Set.of();
        }
        final Object roles = map.get("roles");
        if (!(roles instanceof final List<?> list)) {
            return Set.of();
        }
        final Set<String> result = new LinkedHashSet<>();
        for (final Object role : list) {
            if (role instanceof final String name) {
                result.add(name);
            }
        }
        return result;
    }
}
