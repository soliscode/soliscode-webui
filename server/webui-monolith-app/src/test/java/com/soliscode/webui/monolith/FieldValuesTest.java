/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.protocol.generated.v1.FieldValue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Round-trips every carrier through the proto FieldValue map ↔ FieldMap conversion. */
class FieldValuesTest {

    @Test
    void roundTripsEachCarrier() {
        final FieldMap original = FieldMap.builder()
                .string("s", "hello")
                .int64("i", 42L)
                .float64("f", 3.5)
                .decimal("d", new BigDecimal("1.250"))
                .bool("b", true)
                .build();

        final Map<String, FieldValue> proto = FieldValues.toProtoMap(original);
        final FieldMap back = FieldValues.toFieldMap(proto);

        assertEquals("hello", back.getString("s"));
        assertEquals(42L, back.get("i"));
        assertEquals(3.5, back.get("f"));
        assertEquals(new BigDecimal("1.250"), back.get("d"));
        assertEquals(Boolean.TRUE, back.get("b"));
    }

    @Test
    void decimalRidesAsAString() {
        final FieldValue value = FieldValues.toFieldValue(new BigDecimal("12.34"));
        assertTrue(value.hasDecimalValue(), "decimal carries as a string, never float");
        assertEquals("12.34", value.getDecimalValue());
    }

    @Test
    void enumValueDecodesAsString() {
        final FieldValue enumValue = FieldValue.newBuilder().setEnumValue("BUY").build();
        assertEquals("BUY", assertInstanceOf(String.class, FieldValues.fromFieldValue(enumValue)));
    }

    @Test
    void timestampDecodesAsLong() {
        final FieldValue ts = FieldValue.newBuilder().setTimestampMicros(1_700_000_000_000_000L).build();
        assertEquals(1_700_000_000_000_000L, FieldValues.fromFieldValue(ts));
    }

    @Test
    void unsetValueIsNull() {
        assertEquals(null, FieldValues.fromFieldValue(FieldValue.getDefaultInstance()));
    }

    @Test
    void roundTripsAListValue() {
        // A list command param/result (1.11, #67): a List of scalars ↔ proto ListValue.
        final FieldMap original = FieldMap.builder()
                .put("ids", java.util.List.of("A", "B", "C"))
                .build();
        final Map<String, FieldValue> proto = FieldValues.toProtoMap(original);
        assertTrue(proto.get("ids").hasListValue(), "a List carries as a ListValue");
        assertEquals(3, proto.get("ids").getListValue().getValuesCount());
        assertEquals("A", proto.get("ids").getListValue().getValues(0).getStringValue());

        final Object back = FieldValues.fromFieldValue(proto.get("ids"));
        assertEquals(java.util.List.of("A", "B", "C"),
                assertInstanceOf(java.util.List.class, back));
    }

    @Test
    void preservesAnUnsetListElementAsNullSoTheValidatorRejectsAHole() {
        // A list carrying an unset element decodes to null at that position (not compacted), so the command
        // validator can reject the hole ("item N is required") — parity with the client field contract.
        final FieldValue list = FieldValue.newBuilder()
                .setListValue(com.soliscode.webui.protocol.generated.v1.ListValue.newBuilder()
                        .addValues(FieldValue.newBuilder().setStringValue("A"))
                        .addValues(FieldValue.getDefaultInstance()) // unset
                        .addValues(FieldValue.newBuilder().setStringValue("B")))
                .build();
        assertEquals(java.util.Arrays.asList("A", null, "B"),
                assertInstanceOf(java.util.List.class, FieldValues.fromFieldValue(list)));
    }

    @Test
    void encodesEveryNumberRatherThanSilentlyDroppingTheUnlistedOnes() {
        // An arm-per-exact-type list matched Long and Double and nothing else, so an Integer returned
        // a FieldValue with NO arm set — a value that survives encoding, decodes to nothing, and
        // reads as "the server declined to answer". ADR-0029 §7 makes it reachable: a servicer
        // supplies action defaults as arbitrary Java, where `100` is an `int`.
        assertEquals(100L, FieldValues.toFieldValue(100).getInt64Value());
        assertEquals(7L, FieldValues.toFieldValue((short) 7).getInt64Value());
        assertEquals(3L, FieldValues.toFieldValue((byte) 3).getInt64Value());
        assertEquals(FieldValue.ValueCase.INT64_VALUE, FieldValues.toFieldValue(100).getValueCase());
    }

    @Test
    void widensAFloatRatherThanTruncatingItToAnInteger() {
        // Float is a Number too, so the general arm must not claim it first.
        assertEquals(1.5, FieldValues.toFieldValue(1.5f).getFloat64Value(), 0.0001);
        assertEquals(FieldValue.ValueCase.FLOAT64_VALUE,
                FieldValues.toFieldValue(1.5f).getValueCase());
    }

    @Test
    void stillEncodesNothingForAValueWithNoCarrier() {
        // The fallback is for NUMBERS, not for anything at all — an unmappable object must stay
        // visibly unencoded rather than being stringified into a plausible-looking value.
        assertEquals(FieldValue.ValueCase.VALUE_NOT_SET,
                FieldValues.toFieldValue(new Object()).getValueCase());
    }
}
