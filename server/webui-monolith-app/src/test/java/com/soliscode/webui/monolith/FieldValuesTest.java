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
}
