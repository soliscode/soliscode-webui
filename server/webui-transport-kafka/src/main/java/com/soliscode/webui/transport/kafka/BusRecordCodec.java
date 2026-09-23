package com.soliscode.webui.transport.kafka;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.soliscode.webui.bus.v1.BusRecord;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.ScopeValues;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.protocol.v1.FieldValue;

/**
 * Serializes a {@link RecordDelta} to/from the {@link BusRecord} Protobuf carried as the Kafka
 * message value on the internal record bus (transport-spi.md §Kafka mapping). Field values reuse the
 * SWP {@link FieldValue} typed-scalar carrier so encoding is consistent across the bus and the client
 * wire. The per-(table,partition) seq, source timestamp, and lease epoch travel as transport metadata
 * (Kafka headers / the SPI), never in this payload.
 */
public final class BusRecordCodec {

    private BusRecordCodec() {
    }

    /** Encodes a delta to the bus message value. */
    public static byte[] encode(final RecordDelta delta) {
        return toBusRecord(delta).toByteArray();
    }

    /** Decodes a bus message value back to a delta; throws on malformed/empty input. */
    public static RecordDelta decode(final byte[] bytes) {
        try {
            return toDelta(BusRecord.parseFrom(bytes));
        } catch (final InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("malformed BusRecord", e);
        }
    }

    static BusRecord toBusRecord(final RecordDelta delta) {
        return switch (delta) {
            case Upsert u -> keyed(BusRecord.Kind.KIND_UPSERT, u.key())
                    .putAllFields(toFieldValues(u.fields())).build();
            case Patch p -> keyed(BusRecord.Kind.KIND_PATCH, p.key())
                    .putAllFields(toFieldValues(p.changed())).build();
            case Delete d -> keyed(BusRecord.Kind.KIND_DELETE, d.key()).build();
            case Clear ignored -> BusRecord.newBuilder().setKind(BusRecord.Kind.KIND_CLEAR).build();
        };
    }

    static RecordDelta toDelta(final BusRecord record) {
        // Decode is defensive: the consumer reads bytes from another process/version, so reject
        // structurally-invalid shapes rather than silently dropping payload (e.g. a DELETE carrying
        // fields, or a table-wide CLEAR carrying a key/fields).
        return switch (record.getKind()) {
            case KIND_UPSERT -> new Upsert(RecordKey.of(record.getKey()), toFieldMap(record));
            case KIND_PATCH -> new Patch(RecordKey.of(record.getKey()), toFieldMap(record));
            case KIND_DELETE -> {
                if (record.getFieldsCount() > 0) {
                    throw new IllegalArgumentException("DELETE BusRecord must carry no fields");
                }
                yield new Delete(RecordKey.of(record.getKey()));
            }
            case KIND_CLEAR -> {
                if (!record.getKey().isEmpty() || record.getFieldsCount() > 0) {
                    throw new IllegalArgumentException("CLEAR BusRecord must carry no key or fields");
                }
                yield new Clear();
            }
            case KIND_UNSPECIFIED, UNRECOGNIZED ->
                throw new IllegalArgumentException("BusRecord with unspecified kind");
        };
    }

    private static BusRecord.Builder keyed(final BusRecord.Kind kind, final RecordKey key) {
        return BusRecord.newBuilder().setKind(kind).setKey(key.value());
    }

    private static Map<String, FieldValue> toFieldValues(final FieldMap fields) {
        final Map<String, FieldValue> out = new LinkedHashMap<>();
        for (final String column : fields.columns()) {
            out.put(column, toFieldValue(fields.get(column)));
        }
        return out;
    }

    private static FieldMap toFieldMap(final BusRecord record) {
        final FieldMap.Builder builder = FieldMap.builder();
        record.getFieldsMap().forEach((column, value) -> builder.put(column, fromFieldValue(value)));
        return builder.build();
    }

    private static FieldValue toFieldValue(final Object value) {
        final FieldValue.Builder fv = FieldValue.newBuilder();
        switch (value) {
            case String s -> fv.setStringValue(s);
            case Long l -> fv.setInt64Value(l);
            case Double d -> fv.setFloat64Value(d);
            case BigDecimal bd -> fv.setDecimalValue(bd.toString());
            case Boolean b -> fv.setBoolValue(b);
            case byte[] bytes -> fv.setBytesValue(ByteString.copyFrom(bytes));
            default -> throw new IllegalArgumentException(
                    "unsupported field value type: " + value.getClass().getName());
        }
        return fv.build();
    }

    /**
     * A decimal within the shared text bound, or a malformed-record refusal.
     *
     * <p>NOT canonicalised: a row's decimal keeps the scale its source produced, because that is the
     * value the client displays (ADR-0035 §7). Only a scope value is canonical.
     */
    private static BigDecimal requireDecimal(final String text) {
        final BigDecimal parsed = ScopeValues.parseBounded(text);
        if (parsed == null) {
            throw new IllegalArgumentException(
                    "decimal field value is not a decimal within " + ScopeValues.MAX_DECIMAL_TEXT
                            + " characters (length " + text.length() + ")");
        }
        return parsed;
    }

    private static Object fromFieldValue(final FieldValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case INT64_VALUE -> value.getInt64Value();
            case FLOAT64_VALUE -> value.getFloat64Value();
            // Bounded BEFORE the parse — the parse IS the cost, at ~24 seconds for a million
            // digits, and this runs on the records consumer thread, which is deliberately not
            // per-record contained (#196). The guard at the call site catches a malformed value's
            // throw; it cannot catch the seconds. Refused as malformed so that guard reports it.
            case DECIMAL_VALUE -> requireDecimal(value.getDecimalValue());
            case BOOL_VALUE -> value.getBoolValue();
            case TIMESTAMP_MICROS -> value.getTimestampMicros();
            case ENUM_VALUE -> value.getEnumValue();
            case BYTES_VALUE -> value.getBytesValue().toByteArray();
            // A list value has no scalar carrier over the bus (toFieldValue rejects a List too) — reject it
            // symmetrically rather than leave the switch non-exhaustive, which stops the module compiling.
            case LIST_VALUE -> throw new IllegalArgumentException("list field values are not supported over the bus");
            case VALUE_NOT_SET -> throw new IllegalArgumentException("FieldValue with no value set");
        };
    }
}
