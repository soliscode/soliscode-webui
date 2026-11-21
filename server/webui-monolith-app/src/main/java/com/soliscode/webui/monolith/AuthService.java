/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.net.URL;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import com.soliscode.webui.metadata.ParamValues;

/**
 * Authenticates SWP sessions from the OIDC access token in {@code HELLO}/{@code TOKEN_REFRESH}
 * (doc 09). It is <b>fail-closed by default</b>: when {@code webui.oidc.issuer} is set it validates
 * tokens via {@link OidcTokenValidator}; when it is unset the shipped configuration denies all
 * connections. Accept-all (for the M0/M1 skeleton + tests) requires <em>both</em> an explicit
 * {@code webui.oidc.dev-mode=true} opt-in <em>and</em> the {@code dev} Spring profile — it lives in
 * {@code application-dev.yaml}, never the default {@code application.yaml}. dev-mode without the
 * {@code dev} profile, or under the {@code prod} profile, is rejected at startup, so a default or
 * production deployment can never silently boot accept-all auth. Container-instantiated endpoints
 * reach it via {@link #instance()}.
 */
@Component
public final class AuthService {

    private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);

    /** The subject DEV mode's synthetic principal carries, and the value its subject claim supplies. */
    private static final String DEV_SUBJECT = "dev";
    private static volatile @Nullable AuthService instance;

    private enum Mode { VALIDATE, DEV, DENY }

    /** Set in VALIDATE mode, and only there; DEV and DENY never validate a token. */
    private final @Nullable OidcTokenValidator validator;
    private final Mode mode;

    /**
     * The roles a DEV-mode principal carries (#203).
     *
     * <p>Empty by default, which is what it has always been — and which became a problem the moment
     * the document's {@code requiredRoles} started gating SUBSCRIBE: a bundled app that gates a table
     * on a role has no session that holds one, so the demo fails closed. The commented-out
     * {@code webui.rbac.tables} block in {@code application-demo-system.yaml} existed for exactly that
     * reason and said so; with the document authoritative there is no property left to comment out.
     *
     * <p>So a dev deployment names the roles its accept-all principal holds. It cannot reach
     * production by construction: DEV mode already requires both {@code webui.oidc.dev-mode=true} and
     * the {@code dev} profile, and is refused outright under {@code prod} — the two checks above.
     */
    private final Set<String> devRoles;

    /**
     * What DEV mode's synthetic principal supplies for each declared claim (#197).
     *
     * <p>Coerced at CONSTRUCTION, not per authentication: the values come from a properties file, so
     * they are the same for every session and a bad one is a configuration error that should be a
     * startup failure rather than a subscription that refuses forever. Coercion is what turns the
     * text a properties file can hold into the declared type — {@code ParamValues.coerce} is exactly
     * the "takes the coercion and not the kind check" path its own javadoc describes for a value that
     * arrives as a string.
     */
    private final SessionClaimValues devClaimValues;

    /**
     * Picks the mode from configuration: VALIDATE when {@code webui.oidc.issuer} is set, DEV when
     * {@code webui.oidc.dev-mode=true} under the {@code dev} profile, and DENY otherwise.
     *
     * @param env           the Spring environment the {@code webui.oidc.*} properties and profiles are read from
     * @param sessionClaims the claim model: which claims a token supplies, and the subject claim's name
     * @param session       the session properties; DEV mode reads its {@code dev-claims}
     * @throws IllegalStateException if dev-mode is on under {@code prod} or without {@code dev}, if a
     *                               {@code webui.session.dev-claims} entry names the subject claim, names an
     *                               undeclared claim or does not coerce to its type, or (with an issuer) if
     *                               {@code webui.oidc.jwks-uri} is not a valid URL
     * @throws IllegalArgumentException with an issuer, if {@code webui.oidc.jwks-uri} is neither https nor a
     *                                  loopback host
     */
    public AuthService(final Environment env, final SessionClaims sessionClaims,
            final SessionProperties session) {
        this.devRoles = Set.copyOf(Arrays.stream(env.getProperty("webui.oidc.dev-roles", "").split(","))
                .map(String::trim).filter(role -> !role.isEmpty()).toList());
        this.devClaimValues = devClaims(sessionClaims, session);
        final String issuer = env.getProperty("webui.oidc.issuer", "");
        final boolean devMode = env.getProperty("webui.oidc.dev-mode", Boolean.class, false);
        final boolean prod = env.acceptsProfiles(Profiles.of("prod"));
        final boolean dev = env.acceptsProfiles(Profiles.of("dev"));
        if (!issuer.isBlank()) {
            this.validator = new OidcTokenValidator(issuer,
                    env.getProperty("webui.oidc.audience", ""), jwksUri(env), sessionClaims);
            this.mode = Mode.VALIDATE;
            LOG.info("OIDC auth enabled: issuer={}", issuer);
        } else if (devMode && prod) {
            throw new IllegalStateException("webui.oidc.dev-mode must not be enabled under the "
                    + "'prod' profile — configure webui.oidc.issuer to enable real authentication");
        } else if (devMode && !dev) {
            throw new IllegalStateException("webui.oidc.dev-mode (accept-all auth) requires the "
                    + "'dev' Spring profile — configure webui.oidc.issuer for a real deployment");
        } else if (devMode) {
            this.validator = null;
            this.mode = Mode.DEV;
            LOG.warn("OIDC DEV MODE — accepting ALL tokens. Never enable in production.");
        } else {
            this.validator = null;
            this.mode = Mode.DENY;
            LOG.warn("OIDC not configured (webui.oidc.issuer unset, dev-mode off) — "
                    + "denying all sessions (fail-closed).");
        }
    }

    /**
     * Turn {@code webui.session.dev-claims} into the values DEV mode injects, refusing a
     * configuration that cannot work.
     *
     * <p>Two startup refusals, for the same reason the claim model has its own: these are two keys in
     * one properties file contradicting each other, and the alternative to failing is a dev
     * deployment where every subscription to a scoped table is refused and the reason is only visible
     * to the browser.
     */
    private static SessionClaimValues devClaims(final SessionClaims claims,
            final SessionProperties session) {
        final Map<String, Object> values = new LinkedHashMap<>();
        // The subject first, and not from dev-claims: the subject's VALUE is the principal's subject
        // whatever name it travels under, exactly as the token path reads it from `sub` rather than
        // from a claim of that name. Omitting it would unsupply the subject in dev and refuse every
        // subject-named principal param — the one shape that already worked before #197.
        values.put(claims.subjectClaim(), DEV_SUBJECT);
        for (final Map.Entry<String, String> entry : session.devClaims().entrySet()) {
            final String claim = entry.getKey();
            if (claim.equals(claims.subjectClaim())) {
                throw new IllegalStateException("webui.session.dev-claims." + claim
                        + " names the subject claim, whose value is the principal's subject and is"
                        + " supplied already — remove it, or rename webui.session.subject-claim");
            }
            final String type = claims.typeFor(claim).orElseThrow(() -> new IllegalStateException(
                    "webui.session.dev-claims." + claim + " has no matching webui.session.claims."
                            + claim + " — a value for a claim nothing declares can never be injected"));
            final Object coerced = ParamValues.coerce(type, entry.getValue());
            if (coerced == null) {
                throw new IllegalStateException("webui.session.dev-claims." + claim + "='"
                        + entry.getValue() + "' is not a valid " + type);
            }
            values.put(claim, coerced);
        }
        return new SessionClaimValues(values);
    }

    private static URL jwksUri(final Environment env) {
        final String uri = env.getProperty("webui.oidc.jwks-uri", "");
        try {
            return URI.create(uri).toURL();
        } catch (final Exception e) {
            throw new IllegalStateException("invalid webui.oidc.jwks-uri: " + uri, e);
        }
    }

    @PostConstruct
    void register() {
        instance = this;
    }

    @PreDestroy
    void unregister() {
        instance = null;
    }

    /**
     * The running auth service, or null before startup and after shutdown (container-instantiated
     * endpoints use this).
     *
     * @return the registered service, or null outside the context's lifetime
     */
    public static @Nullable AuthService instance() {
        return instance;
    }

    /**
     * Authenticates a token, returning the identity, or throws if it is not trustworthy.
     *
     * @param token the OIDC access token from {@code HELLO} or {@code TOKEN_REFRESH}; ignored in DEV mode
     * @return the token's identity, or in DEV mode the synthetic {@code dev} principal with the configured
     *         dev roles and claims
     * @throws TokenValidationException in DENY mode ({@code NOT_CONFIGURED}); in VALIDATE mode when the token
     *                                  is null or blank ({@code MISSING}) or fails validation (its reason
     *                                  says why)
     */
    public AuthPrincipal authenticate(final @Nullable String token) throws TokenValidationException {
        return switch (mode) {
            case DEV -> new AuthPrincipal(DEV_SUBJECT, DEV_SUBJECT, devRoles, devClaimValues);
            case DENY -> throw new TokenValidationException("authentication not configured", null,
                    TokenValidationException.Reason.NOT_CONFIGURED);
            case VALIDATE -> validateToken(token);
        };
    }

    private AuthPrincipal validateToken(final @Nullable String token) throws TokenValidationException {
        if (token == null || token.isBlank()) {
            throw new TokenValidationException("missing access token", null,
                    TokenValidationException.Reason.MISSING);
        }
        return Objects.requireNonNull(validator, "VALIDATE mode is set only with a validator").validate(token);
    }
}
