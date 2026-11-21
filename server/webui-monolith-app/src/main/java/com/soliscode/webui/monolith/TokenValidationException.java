/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Locale;

import org.jspecify.annotations.Nullable;

/**
 * Raised when an OIDC access token fails validation (bad signature, wrong issuer, expired, …).
 *
 * <p>The message is for the log. The {@link Reason} is what gets counted and audited (ADR-0044 D1): a
 * fixed value assigned where the failure is known, never text derived from the token.
 */
public final class TokenValidationException extends Exception {

    private static final long serialVersionUID = 1L;

    /**
     * Why a token was refused (ADR-0044 D1). {@link #EXPIRED} and {@link #CLAIMS_REJECTED} are reached
     * only by a token the IdP really signed; every earlier reason can be produced by anyone.
     */
    public enum Reason {
        /** DENY mode: no validator is configured. */
        NOT_CONFIGURED,
        /** No token, or a blank one. */
        MISSING,
        /** Not a JWT, or a payload that is not JSON. */
        MALFORMED,
        /** Unsigned, a disallowed algorithm, a disallowed {@code typ}, a JWE. */
        HEADER_REJECTED,
        /** No key for the token's {@code kid}, or the refetch a miss forces was rate-limited (#269). */
        KEY_NOT_FOUND,
        /** A key was found and the signature does not verify. */
        SIGNATURE_REJECTED,
        /** Genuinely signed, and expired. */
        EXPIRED,
        /** Genuinely signed, and the issuer, audience or a required claim is wrong. */
        CLAIMS_REJECTED,
        /** The validator could not decide: the IdP was unreachable when asked, or anything unforeseen. */
        VALIDATOR_ERROR,
        /** A validly signed REFRESH token for a different subject than the session's. */
        IDENTITY_MISMATCH;

        /**
         * The metric-tag / audit-detail spelling: lowercase snake_case, like every other tag.
         *
         * @return the constant's name in lower case, e.g. {@code key_not_found}
         */
        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Why the token was refused: the fixed value metrics and audit record. */
    private final Reason reason;

    /**
     * A refusal with its fixed reason.
     *
     * @param message for the log only; never counted or audited
     * @param cause   the validator's exception, or null when the refusal is the framework's own
     * @param why     the fixed reason that is counted and audited
     */
    public TokenValidationException(final String message, final @Nullable Throwable cause, final Reason why) {
        super(message, cause);
        this.reason = why;
    }

    /**
     * Why the token was refused.
     *
     * @return the fixed reason, the value metrics and audit record
     */
    public Reason reason() {
        return reason;
    }
}
