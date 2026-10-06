package com.soliscode.webui.monolith;

import java.net.URI;
import java.net.URL;
import java.util.Arrays;
import java.util.Set;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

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

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static volatile AuthService instance;

    private enum Mode { VALIDATE, DEV, DENY }

    private final OidcTokenValidator validator;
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

    public AuthService(final Environment env) {
        this.devRoles = Set.copyOf(Arrays.stream(env.getProperty("webui.oidc.dev-roles", "").split(","))
                .map(String::trim).filter(role -> !role.isEmpty()).toList());
        final String issuer = env.getProperty("webui.oidc.issuer", "");
        final boolean devMode = env.getProperty("webui.oidc.dev-mode", Boolean.class, false);
        final boolean prod = env.acceptsProfiles(Profiles.of("prod"));
        final boolean dev = env.acceptsProfiles(Profiles.of("dev"));
        if (!issuer.isBlank()) {
            this.validator = new OidcTokenValidator(issuer,
                    env.getProperty("webui.oidc.audience", ""), jwksUri(env));
            this.mode = Mode.VALIDATE;
            log.info("OIDC auth enabled: issuer={}", issuer);
        } else if (devMode && prod) {
            throw new IllegalStateException("webui.oidc.dev-mode must not be enabled under the "
                    + "'prod' profile — configure webui.oidc.issuer to enable real authentication");
        } else if (devMode && !dev) {
            throw new IllegalStateException("webui.oidc.dev-mode (accept-all auth) requires the "
                    + "'dev' Spring profile — configure webui.oidc.issuer for a real deployment");
        } else if (devMode) {
            this.validator = null;
            this.mode = Mode.DEV;
            log.warn("OIDC DEV MODE — accepting ALL tokens. Never enable in production.");
        } else {
            this.validator = null;
            this.mode = Mode.DENY;
            log.warn("OIDC not configured (webui.oidc.issuer unset, dev-mode off) — "
                    + "denying all sessions (fail-closed).");
        }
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

    /** The running auth service, or null before startup (container-instantiated endpoints use this). */
    public static AuthService instance() {
        return instance;
    }

    /** Authenticates a token, returning the identity, or throws if it is not trustworthy. */
    public AuthPrincipal authenticate(final String token) throws TokenValidationException {
        return switch (mode) {
            case DEV -> new AuthPrincipal("dev", "dev", devRoles);
            case DENY -> throw new TokenValidationException("authentication not configured", null);
            case VALIDATE -> validateToken(token);
        };
    }

    private AuthPrincipal validateToken(final String token) throws TokenValidationException {
        if (token == null || token.isBlank()) {
            throw new TokenValidationException("missing access token", null);
        }
        return validator.validate(token);
    }
}
