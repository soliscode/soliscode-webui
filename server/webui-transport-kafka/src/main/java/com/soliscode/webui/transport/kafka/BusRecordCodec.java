/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.soliscode.webui.bus.generated.v1.BusRecord;
import com.soliscode.webui.common.field.DecimalValues;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.protocol.generated.v1.FieldValue;

/**
 * Serializes a {@link RecordDelta} to/from the {@link BusRecord} Protobuf carried as the Kafka
 * message value on the internal record bus (transport-spi.md §Kafka mapping). Field values reuse the
 * SWP {@link FieldValue} typed-scalar carrier so encoding is consistent across the bus and the client
 * wire. The per-(table,partition) seq, source timestamp, and lease epoch travel as transport metadata
 * (Kafka headers / the SPI), never in this payload.
 */
public final class BusRecordCodec {

    /**
     * The bound on a ROW's decimal, applied identically when encoding and decoding.
     *
     * <p>A row population, not a param one, and the distinction is the whole reason this constant
     * exists here rather than being borrowed. A param value is an identity value someone typed and is
     * short; a row value came out of a database column, where an unconstrained Postgres {@code
     * numeric} permits 131072 integer digits. An earlier version borrowed the param figure (1024),
     * which made this codec ASYMMETRIC — it would encode a legitimately wide decimal and then refuse
     * to decode it, which is a poison record of one's own making.
     *
     * <p>65536 sits above anything a real source emits and well below the cost cliff: measured,
     * parsing is 109ms at this width against 15 SECONDS at a million digits. It bounds the SCALE by
     * the same figure, because the two costs are different — {@code 1E-2000000000} is thirteen
     * characters whose {@code toPlainString()} is two billion, and that is an {@code OutOfMemoryError}
     * rather than a slow parse.
     */
    private static final int MAX_ROW_DECIMAL = 65536;


    private BusRecordCodec() {
    }

    /**
     * Encodes a delta to the bus message value.
     *
     * @param delta the record change to carry
     * @return the serialized {@link BusRecord}
     * @throws IllegalArgumentException if a field value has a type the bus cannot carry, or is a decimal
     *     wider than the row bound
     */
    public static byte[] encode(final RecordDelta delta) {
        return toBusRecord(delta).toByteArray();
    }

    /**
     * Decodes a bus message value back to a delta; throws on malformed/empty input.
     *
     * @param bytes a Kafka message value from the record bus
     * @return the decoded record change
     * @throws IllegalArgumentException if {@code bytes} is not a well-formed {@link BusRecord}: unparseable,
     *     of unspecified kind, carrying fields or a key its kind forbids, or holding an unsupported or
     *     out-of-bounds field value
     */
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
            out.put(column, toFieldValue(Objects.requireNonNull(fields.get(column),
                    "a FieldMap holds no null value, and this is one of its own columns")));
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
            // Bounded on the way OUT as well, at the same figure as the decode. A codec that
            // encodes what it will not decode produces a record only its author can read: on the
            // delta path the consumer drops it BEFORE advancing lastSeq, so the next record trips
            // onGap and the source re-serves the same row forever; on the snapshot path one row
            // fails the whole table. Failing here puts the error at the adapter, value in hand.
            case BigDecimal bd -> fv.setDecimalValue(requireDecimal(bd.toString()).toString());
            case Boolean b -> fv.setBoolValue(b);
            case byte[] bytes -> fv.setBytesValue(ByteString.copyFrom(bytes));
            default -> throw new IllegalArgumentException(
                    "unsupported field value type: " + value.getClass().getName());
        }
        return fv.build();
    }

    /**
     * A row's decimal within the bound, or a malformed-record refusal.
     *
     * <p>NOT canonicalised: a row keeps the scale its source produced, because that is the value the
     * client displays (ADR-0035 §7). Only a scope value is canonical.
     */
    private static BigDecimal requireDecimal(final String text) {
        final int length = text.length();
        final BigDecimal parsed = DecimalValues.parseBounded(text, MAX_ROW_DECIMAL, MAX_ROW_DECIMAL);
        if (parsed == null) {
            throw new IllegalArgumentException("decimal field value is not a decimal within "
                    + MAX_ROW_DECIMAL + " characters and scale (length " + length + ")");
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
