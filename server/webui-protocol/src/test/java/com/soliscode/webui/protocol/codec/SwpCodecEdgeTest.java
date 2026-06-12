package com.soliscode.webui.protocol.codec;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.v1.Frame;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Ping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Error-path and envelope-edge coverage beyond the shared vectors. */
final class SwpCodecEdgeTest {

    private final SwpCodec codec = new SwpCodec();

    @Test
    void protoDecodeRejectsGarbage() {
        assertThrows(SwpCodecException.class, () -> codec.decodeProto(new byte[] {1, 2, 3, 4}));
    }

    @Test
    void protoDecodeRejectsUnknownType() {
        final byte[] bytes = Frame.newBuilder().setSeq(1).setTypeValue(99).build().toByteArray();
        assertThrows(SwpCodecException.class, () -> codec.decodeProto(bytes));
    }

    @Test
    void protoDecodeRejectsPayloadTypeMismatch() {
        final byte[] bytes = Frame.newBuilder()
                .setSeq(1)
                .setType(MsgType.MSG_TYPE_HELLO)
                .setPayload(com.google.protobuf.ByteString.copyFrom(new byte[] {(byte) 0xFF, 0x01}))
                .build()
                .toByteArray();
        assertThrows(SwpCodecException.class, () -> codec.decodeProto(bytes));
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
