/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.google.protobuf.ByteString;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.metadata.ParamValues;
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.protocol.generated.v1.ListValue;

/**
 * Conversions between SWP proto {@link FieldValue} maps (command params/results) and the domain
 * {@link FieldMap}. The decimal carrier rides the wire as a string (never IEEE float, doc 08); enum and
 * string both carry as a {@code String}.
 */
final class FieldValues {

    private FieldValues() {
    }

    /** Proto param/payload map → {@link FieldMap} (unset entries are skipped). */
    static FieldMap toFieldMap(final Map<String, FieldValue> proto) {
        final FieldMap.Builder builder = FieldMap.builder();
        for (final Map.Entry<String, FieldValue> entry : proto.entrySet()) {
            final Object value = fromFieldValue(entry.getValue());
            if (value != null) {
                builder.put(entry.getKey(), value);
            }
        }
        return builder.build();
    }

    /** {@link FieldMap} → proto map (for a command result payload). */
    static Map<String, FieldValue> toProtoMap(final FieldMap fields) {
        final Map<String, FieldValue> out = new LinkedHashMap<>();
        for (final String column : fields.columns()) {
            out.put(column, toFieldValue(fields.get(column)));
        }
        return out;
    }

    /** Proto value → its carrier, or null for an unset value or a decimal over the length bound. */
    static @Nullable Object fromFieldValue(final FieldValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case INT64_VALUE -> value.getInt64Value();
            case FLOAT64_VALUE -> value.getFloat64Value();
            // Bounded BEFORE the parse, and this is the only place that can be. A param's declared
            // type is not known here — a client may send an int64 param as a DECIMAL carrier — so a
            // length bound applied later in coercion is bypassed by choosing a different carrier.
            // The parse is the cost: `new BigDecimal(...)` on a million digits measured at 24
            // SECONDS, and the frame cap bounds the input without bounding the amplification.
            // Null is the refusal, which fails closed — and it CONFLATES "refused" with "absent",
            // because null already means VALUE_NOT_SET here. For a scope param that costs nothing:
            // the coercion refuses a null and the client is told the value is not a valid decimal.
            // For a COMMAND param it means an over-long value reads as unsent, so a required one is
            // reported missing and an optional one is dropped. That is a worse message than it
            // deserves and a better outcome than it had: before this, the same value was PARSED, and
            // a command param is on the same 24-second amplifier as a scope param was.
            case DECIMAL_VALUE -> value.getDecimalValue().length() > ParamValues.MAX_DECIMAL_TEXT
                    ? null
                    : new BigDecimal(value.getDecimalValue());
            case BOOL_VALUE -> value.getBoolValue();
            case TIMESTAMP_MICROS -> value.getTimestampMicros();
            case ENUM_VALUE -> value.getEnumValue();
            case BYTES_VALUE -> value.getBytesValue().toByteArray();
            // A list command param/result (1.11, #67): a List of the decoded element values. An unset
            // FieldValue decodes to a null at that position (never compacted away), so the command
            // validator rejects a hole ("item N is required") — parity with the client field contract,
            // which forbids holes. Compacting would silently change the routed/audited value.
            case LIST_VALUE -> {
                final List<Object> list = new ArrayList<>();
                for (final FieldValue element : value.getListValue().getValuesList()) {
                    list.add(fromFieldValue(element));
                }
                yield list;
            }
            case VALUE_NOT_SET -> null;
        };
    }

    /** A carrier → its proto value; null, or a type with no arm, encodes as an unset value. */
    static FieldValue toFieldValue(final @Nullable Object value) {
        final FieldValue.Builder field = FieldValue.newBuilder();
        if (value instanceof final String string) {
            field.setStringValue(string);
        } else if (value instanceof final Long int64) {
            field.setInt64Value(int64);
        } else if (value instanceof final Double float64) {
            field.setFloat64Value(float64);
        } else if (value instanceof final BigDecimal decimal) {
            field.setDecimalValue(decimal.toPlainString());
        } else if (value instanceof final Boolean bool) {
            field.setBoolValue(bool);
        } else if (value instanceof final byte[] bytes) {
            field.setBytesValue(ByteString.copyFrom(bytes));
        } else if (value instanceof final List<?> list) {
            final ListValue.Builder listValue = ListValue.newBuilder();
            for (final Object element : list) {
                listValue.addValues(toFieldValue(element));
            }
            field.setListValue(listValue);
        } else if (value instanceof final Float float32) {
            field.setFloat64Value(float32);
        } else if (value instanceof final Number number) {
            // Integer, Short, Byte, AtomicLong… An arm-per-exact-type list silently encoded every one
            // of these as an EMPTY FieldValue — no arm matched, and the builder was returned unset. On
            // the row path that was mostly theoretical, because a data source hands over the types it
            // declared. ADR-0029 §7 makes it reachable: a servicer supplies action defaults as
            // arbitrary Java, where `100` is an `int`, and the default would have arrived as nothing.
            //
            // Float is taken FIRST, above the general Number, so it widens to float64 rather than
            // truncating to int64.
            field.setInt64Value(number.longValue());
        }
        return field.build();
    }
}
