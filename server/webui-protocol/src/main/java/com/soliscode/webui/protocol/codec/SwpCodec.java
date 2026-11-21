/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol.codec;

import java.util.EnumMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import com.soliscode.webui.protocol.generated.v1.ActionLog;
import com.soliscode.webui.protocol.generated.v1.ActionParams;
import com.soliscode.webui.protocol.generated.v1.ActionParamsGet;
import com.soliscode.webui.protocol.generated.v1.Bye;
import com.soliscode.webui.protocol.generated.v1.ClientMetrics;
import com.soliscode.webui.protocol.generated.v1.Command;
import com.soliscode.webui.protocol.generated.v1.CommandAck;
import com.soliscode.webui.protocol.generated.v1.CommandReject;
import com.soliscode.webui.protocol.generated.v1.CommandResult;
import com.soliscode.webui.protocol.generated.v1.CommandTimeout;
import com.soliscode.webui.protocol.generated.v1.Delta;
import com.soliscode.webui.protocol.generated.v1.Error;
import com.soliscode.webui.protocol.generated.v1.Frame;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.Locate;
import com.soliscode.webui.protocol.generated.v1.Located;
import com.soliscode.webui.protocol.generated.v1.Metadata;
import com.soliscode.webui.protocol.generated.v1.MetadataGet;
import com.soliscode.webui.protocol.generated.v1.MetadataUpdate;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Notification;
import com.soliscode.webui.protocol.generated.v1.NotificationGap;
import com.soliscode.webui.protocol.generated.v1.Notifications;
import com.soliscode.webui.protocol.generated.v1.NotificationsGet;
import com.soliscode.webui.protocol.generated.v1.Ping;
import com.soliscode.webui.protocol.generated.v1.Pong;
import com.soliscode.webui.protocol.generated.v1.Range;
import com.soliscode.webui.protocol.generated.v1.Ranged;
import com.soliscode.webui.protocol.generated.v1.Refresh;
import com.soliscode.webui.protocol.generated.v1.Refreshed;
import com.soliscode.webui.protocol.generated.v1.Resumed;
import com.soliscode.webui.protocol.generated.v1.Snapshot;
import com.soliscode.webui.protocol.generated.v1.SubState;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.generated.v1.Subscribed;
import com.soliscode.webui.protocol.generated.v1.TableStatus;
import com.soliscode.webui.protocol.generated.v1.TokenRefresh;
import com.soliscode.webui.protocol.generated.v1.Unsubscribe;
import com.soliscode.webui.protocol.generated.v1.ViewportUpdate;
import com.soliscode.webui.protocol.generated.v1.Welcome;
import com.soliscode.webui.protocol.generated.v1.WsDelete;
import com.soliscode.webui.protocol.generated.v1.WsGet;
import com.soliscode.webui.protocol.generated.v1.WsList;
import com.soliscode.webui.protocol.generated.v1.WsPut;
import com.soliscode.webui.protocol.generated.v1.WsResult;

/**
 * SWP codec (doc 08): Protobuf binary and the custom JSON envelope.
 *
 * <p>The JSON encoding is not the standard Protobuf-JSON mapping of {@code Frame}
 * (which would base64 the payload): the envelope carries seq/type/subId/correlation
 * as JSON numbers (type as the short enum name, e.g. {@code "HELLO"}) and payload as
 * the typed message rendered per the proto3 JSON mapping. Key order is canonical
 * (seq, type, subId, correlation, payload); zero subId/correlation are omitted.
 * Canonical forms are pinned by the shared vectors in {@code protocol/swp/vectors}.
 */
public final class SwpCodec {

    private static final String TYPE_PREFIX = "MSG_TYPE_";
    private static final Map<MsgType, Message> PROTOTYPES = new EnumMap<>(MsgType.class);

    static {
        PROTOTYPES.put(MsgType.MSG_TYPE_HELLO, Hello.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_WELCOME, Welcome.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_PING, Ping.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_PONG, Pong.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_ERROR, Error.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_TOKEN_REFRESH, TokenRefresh.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_BYE, Bye.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_RESUMED, Resumed.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_SUBSCRIBE, Subscribe.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_SUBSCRIBED, Subscribed.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeReject.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, SubscribeUpdate.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_VIEWPORT, ViewportUpdate.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_SNAPSHOT, Snapshot.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_DELTA, Delta.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_TABLE_STATUS, TableStatus.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_SUB_STATE, SubState.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_REFRESH, Refresh.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_REFRESHED, Refreshed.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_UNSUBSCRIBE, Unsubscribe.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_LOCATE, Locate.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_LOCATED, Located.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_RANGE, Range.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_RANGED, Ranged.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_COMMAND, Command.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_COMMAND_ACK, CommandAck.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_COMMAND_RESULT, CommandResult.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_COMMAND_REJECT, CommandReject.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_COMMAND_TIMEOUT, CommandTimeout.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_ACTION_PARAMS_GET, ActionParamsGet.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_ACTION_PARAMS, ActionParams.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_METADATA_GET, MetadataGet.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_METADATA, Metadata.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_WS_GET, WsGet.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_WS_PUT, WsPut.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_WS_LIST, WsList.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_WS_DELETE, WsDelete.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_WS_RESULT, WsResult.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_METADATA_UPDATE, MetadataUpdate.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_NOTIFICATION, Notification.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_ACTION_LOG, ActionLog.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_CLIENT_METRICS, ClientMetrics.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_NOTIFICATION_GAP, NotificationGap.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_NOTIFICATIONS_GET, NotificationsGet.getDefaultInstance());
        PROTOTYPES.put(MsgType.MSG_TYPE_NOTIFICATIONS, Notifications.getDefaultInstance());
    }

    /** JSON envelope numbers must be exact: bound to the JS safe-integer range (2^53 - 1). */
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;
    /** {@code sub_id} is a uint32 (frame.proto); carried as its unsigned value in JSON. */
    private static final long MAX_UINT32 = 4294967295L;

    private final ObjectMapper mapper = new ObjectMapper();
    private final JsonFormat.Printer payloadPrinter =
            JsonFormat.printer().omittingInsignificantWhitespace();
    // Unknown payload fields are ignored — ADR-0015 compatibility rule, matching
    // binary protobuf semantics.
    private final JsonFormat.Parser payloadParser = JsonFormat.parser().ignoringUnknownFields();

    /** Encodes to Protobuf wire bytes ({@code swp.v1.proto}). */
    public byte[] encodeProto(final SwpFrame frame) {
        final Message payload = checkedPayload(frame);
        return Frame.newBuilder()
                .setSeq(frame.seq())
                .setType(frame.type())
                .setSubId(frame.subId())
                .setCorrelation(frame.correlation())
                .setPayload(payload == null ? ByteString.EMPTY : payload.toByteString())
                .build()
                .toByteArray();
    }

    /** Decodes Protobuf wire bytes ({@code swp.v1.proto}). */
    public SwpFrame decodeProto(final byte[] bytes) {
        final Frame envelope;
        try {
            envelope = Frame.parseFrom(bytes);
        } catch (final InvalidProtocolBufferException e) {
            throw new SwpCodecException("malformed frame", e);
        }
        // Type 0 is "no type" — what empty bytes, or bytes of only unknown fields, parse to — not a newer
        // minor's frame: malformed, so it counts towards a close rather than being answered forever.
        if (envelope.getType() == MsgType.MSG_TYPE_UNSPECIFIED) {
            throw new SwpCodecException("frame has no type");
        }
        final Message prototype = PROTOTYPES.get(envelope.getType());
        if (prototype == null) {
            throw new SwpUnsupportedTypeException(envelope.getType(), envelope.getCorrelation());
        }
        final Message payload;
        try {
            payload = prototype.getParserForType().parseFrom(envelope.getPayload());
        } catch (final InvalidProtocolBufferException e) {
            throw new SwpCodecException("malformed payload for " + envelope.getType(), e);
        }
        return new SwpFrame(
                envelope.getSeq(),
                envelope.getType(),
                envelope.getSubId(),
                envelope.getCorrelation(),
                payload);
    }

    /** Encodes to the canonical JSON envelope ({@code swp.v1.json}): compact, fixed key order. */
    public String encodeJson(final SwpFrame frame) {
        final Message payload = checkedPayload(frame);
        final ObjectNode envelope = mapper.createObjectNode();
        envelope.put("seq", requireJsonSafe(frame.seq(), "seq"));
        envelope.put("type", shortName(frame.type()));
        if (frame.subId() != 0) {
            // subId is a uint32 held in a signed int (protobuf-java convention); emit its
            // unsigned value so the JSON matches the TS codec for the full uint32 range.
            envelope.put("subId", Integer.toUnsignedLong(frame.subId()));
        }
        if (frame.correlation() != 0) {
            envelope.put("correlation", requireJsonSafe(frame.correlation(), "correlation"));
        }
        if (payload != null) {
            try {
                envelope.set("payload", mapper.readTree(payloadPrinter.print(payload)));
            } catch (final Exception e) {
                throw new SwpCodecException("payload JSON rendering failed", e);
            }
        }
        return envelope.toString();
    }

    /** Decodes the canonical JSON envelope ({@code swp.v1.json}). */
    public SwpFrame decodeJson(final String text) {
        final JsonNode envelope;
        try {
            envelope = mapper.readTree(text);
        } catch (final Exception e) {
            throw new SwpCodecException("malformed JSON frame", e);
        }
        if (envelope == null || !envelope.isObject()) {
            throw new SwpCodecException("JSON frame must be an object");
        }
        // Unknown envelope keys are deliberately ignored — same forward-compatibility
        // rule as binary protobuf, where a new Frame field is ignored by old decoders
        // (ADR-0015). Known fields, when present, are strictly typed.
        final MsgType type = typeFromShortName(envelope.path("type").asText());
        final Message prototype = requirePrototype(type);
        final Message.Builder builder = prototype.newBuilderForType();
        if (envelope.has("payload")) {
            try {
                payloadParser.merge(envelope.get("payload").toString(), builder);
            } catch (final InvalidProtocolBufferException e) {
                throw new SwpCodecException("malformed payload for " + type, e);
            }
        }
        return new SwpFrame(
                readUint(envelope, "seq"),
                type,
                readUint32(envelope, "subId"),
                readUint(envelope, "correlation"),
                builder.build());
    }

    private static long readUint(final JsonNode envelope, final String field) {
        return readUint(envelope, field, MAX_SAFE_INTEGER);
    }

    private static long readUint(final JsonNode envelope, final String field, final long max) {
        final JsonNode node = envelope.get(field);
        if (node == null) {
            return 0; // proto3 parity: absent scalar == default
        }
        if (!node.canConvertToExactIntegral() || node.asLong() < 0 || node.asLong() > max) {
            throw new SwpCodecException(field + " must be a non-negative integer <= " + max);
        }
        return node.asLong();
    }

    /** Reads a uint32 field and stores it the protobuf-java way: as a signed int whose
     *  bits are the uint32 (so {@code 4294967295} round-trips through {@code -1}). */
    private static int readUint32(final JsonNode envelope, final String field) {
        return (int) readUint(envelope, field, MAX_UINT32);
    }

    private static long requireJsonSafe(final long value, final String field) {
        if (value < 0 || value > MAX_SAFE_INTEGER) {
            throw new SwpCodecException(field + " outside the JSON-safe range: "
                    + Long.toUnsignedString(value));
        }
        return value;
    }

    private static Message checkedPayload(final SwpFrame frame) {
        final Message prototype = requirePrototype(frame.type());
        final Message payload = frame.payload();
        if (payload != null
                && !payload.getDescriptorForType().equals(prototype.getDescriptorForType())) {
            throw new SwpCodecException("payload " + payload.getDescriptorForType().getFullName()
                    + " does not match frame type " + frame.type());
        }
        return payload;
    }

    private static Message requirePrototype(final MsgType type) {
        final Message prototype = PROTOTYPES.get(type);
        if (prototype == null) {
            throw new SwpCodecException("unsupported message type: " + type);
        }
        return prototype;
    }

    private static String shortName(final MsgType type) {
        return type.name().substring(TYPE_PREFIX.length());
    }

    private static MsgType typeFromShortName(final String name) {
        try {
            return MsgType.valueOf(TYPE_PREFIX + name);
        } catch (final IllegalArgumentException e) {
            throw new SwpCodecException("unsupported message type: " + name, e);
        }
    }
}
