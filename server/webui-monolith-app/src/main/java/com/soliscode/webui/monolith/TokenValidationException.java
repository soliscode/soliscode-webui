package com.soliscode.webui.monolith;

/** Raised when an OIDC access token fails validation (bad signature, wrong issuer, expired, …). */
public final class TokenValidationException extends Exception {

    private static final long serialVersionUID = 1L;

    public TokenValidationException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
