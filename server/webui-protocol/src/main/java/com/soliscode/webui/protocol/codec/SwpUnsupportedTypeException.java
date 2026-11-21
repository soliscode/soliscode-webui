/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol.codec;

import com.soliscode.webui.protocol.generated.v1.MsgType;

/**
 * A well-formed envelope whose type this codec has no payload for — a frame from a newer minor, or one
 * that is not a frame type at all. Not a MALFORMED frame: doc 08 §Versioning answers it
 * {@code ERROR{UNSUPPORTED_TYPE}} without closing, so a receiver must be able to tell the two apart
 * (#267). Thrown by {@code decodeProto} only, the decoder the socket uses; type 0 is never this.
 * Carries the envelope's correlation, so the reply can name the request it answers.
 */
public final class SwpUnsupportedTypeException extends SwpCodecException {

    private final long correlation;

    public SwpUnsupportedTypeException(final MsgType type, final long frameCorrelation) {
        super("unsupported message type: " + type);
        this.correlation = frameCorrelation;
    }

    /** The envelope's correlation, 0 if it carried none. */
    public long correlation() {
        return correlation;
    }
}
