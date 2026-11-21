/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol.codec;

import com.google.protobuf.Message;
import com.soliscode.webui.protocol.generated.v1.MsgType;

/**
 * A decoded SWP frame: envelope fields plus the typed payload message
 * (doc 08, section "Frame envelope"). {@code subId} 0 means session scope;
 * {@code correlation} 0 means uncorrelated.
 */
public record SwpFrame(long seq, MsgType type, int subId, long correlation, Message payload) {

    public static SwpFrame of(final long seq, final MsgType type, final Message payload) {
        return new SwpFrame(seq, type, 0, 0, payload);
    }
}
