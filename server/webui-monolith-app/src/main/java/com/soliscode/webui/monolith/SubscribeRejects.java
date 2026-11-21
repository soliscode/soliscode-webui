/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Objects;

import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;
import com.soliscode.webui.view.FilterCompileException;

/**
 * The per-subscription {@code SUBSCRIBE_REJECT} frames, as values.
 *
 * <p>Extracted from {@link ResumableSession} because the reject codes carry decisions that are easy to
 * get wrong from inside a 2,000-line session class, and easier to review together: which code a failure
 * takes is a client-visible contract, not a formatting choice. The client treats
 * {@code LIMIT_EXCEEDED} as STRUCTURAL and tears a confirmed stream down on it, while
 * {@code INVALID_PARAMS} rejects only the attempted update and leaves the live stream intact — so the
 * difference between them is whether a user whose scope grew too large keeps the panel they had.
 */
final class SubscribeRejects {

    private SubscribeRejects() {
    }

    /** A filter the server will not compile; the live stream survives. */
    static SubscribeReject filter(final String message) {
        return of(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER, "invalid filter: " + message);
    }

    /** A filter compile failure's message: the exception is final, and its one constructor takes a non-null one. */
    static String messageOf(final FilterCompileException e) {
        return Objects.requireNonNull(e.getMessage(),
                "FilterCompileException is final, and its one constructor takes a non-null message");
    }

    /** A limit the subscription exceeded. Structural on the client — it tears the stream down. */
    static SubscribeReject limit(final String message) {
        return of(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_LIMIT_EXCEEDED, message);
    }

    /** Params the client sent that cannot be served. */
    static SubscribeReject params(final String message) {
        return of(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS, "invalid params: " + message);
    }

    /**
     * Params the SESSION cannot supply (ADR-0035 §6, §7, #186).
     *
     * <p>Same code, different sentence, and the distinction is the point: 1.18 collapsed §7's promised
     * "refused value" code into {@code INVALID_PARAMS}, whose own comment already names a principal
     * param's cases, so there is no member to add. But "invalid params" would tell a user their own
     * session identity is something they got wrong — about the one kind of value §6 forbids them to
     * supply at all.
     */
    static SubscribeReject bySession(final String message) {
        return of(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS,
                "cannot serve this session: " + message);
    }

    private static SubscribeReject of(final SubscribeRejectCode code, final String message) {
        return SubscribeReject.newBuilder().setCode(code).setMessage(message).build();
    }
}
