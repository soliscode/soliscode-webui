/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol.codec;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.generated.v1.Frame;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Ping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Error-path and envelope-edge coverage beyond the shared vectors. */
final class SwpCodecEdgeTest {

    private final SwpCodec codec = new SwpCodec();

    @Test
    void protoDecodeRejectsGarbage() {
        final SwpCodecException e =
                assertThrows(SwpCodecException.class, () -> codec.decodeProto(new byte[] {1, 2, 3, 4}));
        assertFalse(e instanceof SwpUnsupportedTypeException, "garbage is malformed, not an unknown type");
    }

    @Test
    void protoDecodeRejectsUnknownType() {
        // A distinct type, with the envelope's correlation: doc 08 answers it ERROR{UNSUPPORTED_TYPE}
        // without closing, where a malformed frame counts towards a close (#267).
        final byte[] bytes =
                Frame.newBuilder().setSeq(1).setTypeValue(99).setCorrelation(42).build().toByteArray();
        final SwpUnsupportedTypeException e =
                assertThrows(SwpUnsupportedTypeException.class, () -> codec.decodeProto(bytes));
        assertEquals(42L, e.correlation());
    }

    @Test
    void anEnvelopeWithNoTypeIsMalformedNotUnsupported() {
        // Empty bytes parse to the default envelope (type 0): answered as unsupported, it would never count
        // towards the malformed close (#267 review).
        final SwpCodecException e = assertThrows(SwpCodecException.class, () -> codec.decodeProto(new byte[0]));
        assertFalse(e instanceof SwpUnsupportedTypeException, "type 0 is no type, not a newer one");
    }

    @Test
    void protoDecodeRejectsPayloadTypeMismatch() {
        final byte[] bytes = Frame.newBuilder()
                .setSeq(1)
                .setType(MsgType.MSG_TYPE_HELLO)
                .setPayload(com.google.protobuf.ByteString.copyFrom(new byte[] {(byte) 0xFF, 0x01}))
                .build()
                .toByteArray();
        final SwpCodecException e = assertThrows(SwpCodecException.class, () -> codec.decodeProto(bytes));
        assertFalse(e instanceof SwpUnsupportedTypeException, "a known type with a bad payload is malformed");
    }

    @Test
    void jsonDecodeRejectsMalformedText() {
        assertThrows(SwpCodecException.class, () -> codec.decodeJson("{not json"));
    }

    @Test
    void jsonDecodeRejectsNonObject() {
        assertThrows(SwpCodecException.class, () -> codec.decodeJson("[1,2]"));
    }

    @Test
    void jsonDecodeRejectsUnknownTypeName() {
        assertThrows(SwpCodecException.class, () -> codec.decodeJson("{\"seq\":1,\"type\":\"NOPE\"}"));
    }

    @Test
    void jsonDecodeRejectsBadPayload() {
        assertThrows(SwpCodecException.class,
                () -> codec.decodeJson("{\"seq\":1,\"type\":\"PING\",\"payload\":{\"ts\":\"abc\"}}"));
    }

    @Test
    void encodeRejectsUnsupportedType() {
        final SwpFrame frame = SwpFrame.of(1, MsgType.MSG_TYPE_UNSPECIFIED, null);
        assertThrows(SwpCodecException.class, () -> codec.encodeProto(frame));
        assertThrows(SwpCodecException.class, () -> codec.encodeJson(frame));
    }

    @Test
    void jsonEncodeRejectsUnsafeSeqAndCorrelation() {
        final SwpFrame bigSeq = new SwpFrame(1L << 53, MsgType.MSG_TYPE_PING, 0, 0, null);
        assertThrows(SwpCodecException.class, () -> codec.encodeJson(bigSeq));
        final SwpFrame bigCorr = new SwpFrame(1, MsgType.MSG_TYPE_PING, 0, 1L << 53, null);
        assertThrows(SwpCodecException.class, () -> codec.encodeJson(bigCorr));
        // Binary stays exact for the full uint64 range.
        assertEquals(1L << 60, codec.decodeProto(codec.encodeProto(
                new SwpFrame(1L << 60, MsgType.MSG_TYPE_PING, 0, 0, null))).seq());
    }

    @Test
    void jsonDecodeRejectsUnsafeOrMistypedEnvelopeNumbers() {
        assertThrows(SwpCodecException.class,
                () -> codec.decodeJson("{\"seq\":9007199254740992,\"type\":\"PING\"}"));
        assertThrows(SwpCodecException.class,
                () -> codec.decodeJson("{\"seq\":-1,\"type\":\"PING\"}"));
        assertThrows(SwpCodecException.class,
                () -> codec.decodeJson("{\"seq\":1.5,\"type\":\"PING\"}"));
        assertThrows(SwpCodecException.class,
                () -> codec.decodeJson("{\"seq\":1,\"subId\":\"3\",\"type\":\"PING\"}"));
    }

    @Test
    void jsonDecodeIgnoresUnknownEnvelopeKeys() {
        final SwpFrame decoded =
                codec.decodeJson("{\"seq\":1,\"type\":\"PING\",\"sub_id\":7,\"future\":true}");
        assertEquals(0, decoded.subId());
    }

    @Test
    void encodeRejectsPayloadTypeMismatch() {
        final SwpFrame mismatched =
                SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Ping.getDefaultInstance());
        assertThrows(SwpCodecException.class, () -> codec.encodeProto(mismatched));
        assertThrows(SwpCodecException.class, () -> codec.encodeJson(mismatched));
    }

    @Test
    void subIdCarriesFullUnsignedUint32RangeThroughJson() {
        // 4294967295 (uint32 max) is -1 as a signed int (protobuf-java convention).
        final SwpFrame maxed = new SwpFrame(4, MsgType.MSG_TYPE_PING, -1, 0, Ping.getDefaultInstance());
        assertEquals("{\"seq\":4,\"type\":\"PING\",\"subId\":4294967295,\"payload\":{}}",
                codec.encodeJson(maxed));
        assertEquals(-1, codec.decodeJson(codec.encodeJson(maxed)).subId());
        // matches the Protobuf path (uint32 -1 bits)
        assertEquals(-1, codec.decodeProto(codec.encodeProto(maxed)).subId());
    }

    @Test
    void jsonDecodeRejectsSubIdAboveUint32() {
        assertThrows(SwpCodecException.class,
                () -> codec.decodeJson("{\"seq\":1,\"type\":\"PING\",\"subId\":4294967296}"));
    }

    @Test
    void missingPayloadDecodesToDefaultInstance() {
        final SwpFrame decoded = codec.decodeJson("{\"seq\":3,\"type\":\"PING\"}");
        assertEquals(Ping.getDefaultInstance(), decoded.payload());
        assertEquals(0, decoded.subId());
        assertEquals(0, decoded.correlation());
    }

    @Test
    void nullPayloadEncodesAsEmptyAndOmitsJsonPayload() {
        final SwpFrame frame = SwpFrame.of(5, MsgType.MSG_TYPE_PING, null);
        assertEquals("{\"seq\":5,\"type\":\"PING\"}", codec.encodeJson(frame));
        final SwpFrame decoded = codec.decodeProto(codec.encodeProto(frame));
        assertEquals(Ping.getDefaultInstance(), decoded.payload());
    }
}
