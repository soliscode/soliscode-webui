package com.soliscode.webui.monolith;

import java.net.URL;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.JWSKeySelector;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.ConfigurableJWTProcessor;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

/**
 * Validates an OIDC access token (doc 09 §Authentication): RS256 signature against the issuer's
 * JWKS (cached, key-rotation aware), exact-match {@code iss}, {@code exp}, and required claims;
 * then extracts the subject, username, and realm roles. The framework never stores credentials —
 * it only verifies tokens minted by the IdP (Keycloak in reference; any OIDC provider via config).
 *
 * <p>Thread-safe and reusable (the nimbus processor + JWKS source cache are concurrent).
 */
public final class OidcTokenValidator {

    private static final Logger log = LoggerFactory.getLogger(OidcTokenValidator.class);

    private final ConfigurableJWTProcessor<SecurityContext> processor;

    /** Which claims to pull from a token, and the type each must arrive as (#197). */
    private final SessionClaims sessionClaims;

    public OidcTokenValidator(final String issuer, final String audience, final URL jwkSetUri,
            final SessionClaims claimModel) {
        this.sessionClaims = claimModel;
        requireSecureJwks(jwkSetUri);
        final JWKSource<SecurityContext> jwkSource = JWKSourceBuilder.create(jwkSetUri).build();
        // RS256-only key selector: the processor gives no verifier path to HS* tokens (key
        // confusion) and rejects unsigned/plain JWTs (alg:none).
        final JWSKeySelector<SecurityContext> keySelector =
                new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, jwkSource);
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

    /** The JWKS must be fetched over TLS in production; only loopback is allowed in the clear (tests). */
    private static void requireSecureJwks(final URL jwkSetUri) {
        final String host = jwkSetUri.getHost();
        final boolean loopback = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host);
        if (!"https".equalsIgnoreCase(jwkSetUri.getProtocol()) && !loopback) {
            throw new IllegalArgumentException("JWKS URI must use https: " + jwkSetUri);
        }
    }

    /** Validates {@code token} and returns its identity, or throws if it is not trustworthy. */
    public AuthPrincipal validate(final String token) throws TokenValidationException {
        final JWTClaimsSet claims;
        try {
            claims = processor.process(token, null);
        } catch (final Exception e) {
            throw new TokenValidationException("token rejected: " + e.getMessage(), e);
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
                (claim, raw) -> log.warn("claim '{}' is declared as {} but this token carries a {} "
                        + "— ignoring it, so any principal param naming it will be refused",
                        claim, sessionClaims.typeFor(claim).orElse("?"),
                        raw.getClass().getSimpleName()));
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
