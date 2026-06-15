package com.soliscode.webui.monolith;

import java.net.URI;
import java.net.URL;
import java.util.Set;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Authenticates SWP sessions from the OIDC access token in {@code HELLO}/{@code TOKEN_REFRESH}
 * (doc 09). When {@code webui.oidc.issuer} is configured it validates tokens via
 * {@link OidcTokenValidator} (signature/iss/aud/exp); when it is not, it runs in <b>dev mode</b> —
 * accepting any token as an anonymous principal — so the M0/M1 skeleton and tests keep working
 * until an IdP is wired. Container-instantiated endpoints reach it via {@link #instance()}.
 */
@Component
public final class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static volatile AuthService instance;

    private final OidcTokenValidator validator;

    public AuthService(final Environment env) {
        final String issuer = env.getProperty("webui.oidc.issuer", "");
        if (issuer.isBlank()) {
            this.validator = null;
            log.warn("OIDC auth disabled (webui.oidc.issuer unset) — accepting all tokens (dev mode)");
        } else {
            final String audience = env.getProperty("webui.oidc.audience", "");
            this.validator = new OidcTokenValidator(issuer, audience, jwksUri(env));
            log.info("OIDC auth enabled: issuer={} audience={}", issuer, audience);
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

    public boolean devMode() {
        return validator == null;
    }

    /** Authenticates a token, returning the identity, or throws if it is not trustworthy. */
    public AuthPrincipal authenticate(final String token) throws TokenValidationException {
        if (validator == null) {
            return new AuthPrincipal("dev", "dev", Set.of());
        }
        if (token == null || token.isBlank()) {
            throw new TokenValidationException("missing access token", null);
        }
        return validator.validate(token);
    }
}
