/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol.codec;

/** Decode/encode failure; maps to {@code ERROR_CODE_MALFORMED}/{@code UNSUPPORTED_TYPE} (doc 08). */
public class SwpCodecException extends RuntimeException {

    public SwpCodecException(final String message) {
        super(message);
    }

    public SwpCodecException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
