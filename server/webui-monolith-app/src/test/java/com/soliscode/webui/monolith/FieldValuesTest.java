package com.soliscode.webui.monolith;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.protocol.v1.FieldValue;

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
                .setListValue(com.soliscode.webui.protocol.v1.ListValue.newBuilder()
                        .addValues(FieldValue.newBuilder().setStringValue("A"))
                        .addValues(FieldValue.getDefaultInstance()) // unset
                        .addValues(FieldValue.newBuilder().setStringValue("B")))
                .build();
        assertEquals(java.util.Arrays.asList("A", null, "B"),
                assertInstanceOf(java.util.List.class, FieldValues.fromFieldValue(list)));
    }
}
