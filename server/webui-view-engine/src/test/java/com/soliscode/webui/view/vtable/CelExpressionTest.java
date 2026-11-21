/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compiled CEL expressions over typed columns: comparisons, arithmetic, decimal-as-double, errors. */
class CelExpressionTest {

    @Test
    void reportsTheStaticResultKind() {
        final Map<String, FieldType> schema = Map.of(
                "n", FieldType.INT64, "f", FieldType.FLOAT64, "s", FieldType.STRING, "b", FieldType.BOOL);
        assertEquals(CelExpression.ResultKind.BOOL,
                CelExpression.compile("n > 0", schema).resultKind());
        assertEquals(CelExpression.ResultKind.INT,
                CelExpression.compile("n * 2", schema).resultKind());
        assertEquals(CelExpression.ResultKind.DOUBLE,
                CelExpression.compile("f + 1.0", schema).resultKind());
        assertEquals(CelExpression.ResultKind.STRING,
                CelExpression.compile("s + '!'", schema).resultKind());
        assertEquals(CelExpression.ResultKind.BOOL,
                CelExpression.compile("b", schema).resultKind());
    }

    @Test
    void reportsNullAndOtherForUnmappedResults() {
        // null is its own kind (a derive may carry it as absent); a list, bytes, and an UNSIGNED int (no
        // signed carrier — would wrap) all report OTHER so they can't silently mis-carry into a column.
        assertEquals(CelExpression.ResultKind.NULL, CelExpression.compile("null", Map.of()).resultKind());
        assertEquals(CelExpression.ResultKind.OTHER, CelExpression.compile("[1, 2]", Map.of()).resultKind());
        assertEquals(CelExpression.ResultKind.OTHER, CelExpression.compile("b'x'", Map.of()).resultKind());
        assertEquals(CelExpression.ResultKind.OTHER,
                CelExpression.compile("uint(n)", Map.of("n", FieldType.INT64)).resultKind());
    }

    @Test
    void evaluatesIntComparisonAndArithmetic() {
        final CelExpression filter = CelExpression.compile("qty != 0", Map.of("qty", FieldType.INT64));
        assertTrue(filter.evalBoolean(FieldMap.builder().int64("qty", 5).build()));
        assertFalse(filter.evalBoolean(FieldMap.builder().int64("qty", 0).build()));

        final CelExpression product = CelExpression.compile("qty * 2", Map.of("qty", FieldType.INT64));
        assertEquals(10L, product.eval(FieldMap.builder().int64("qty", 5).build()));
    }

    @Test
    void evaluatesDoubleDecimalStringAndBoolColumns() {
        final CelExpression expr = CelExpression.compile(
                "px > 2.0 && price > 1.5 && name == 'X' && flag",
                Map.of("px", FieldType.FLOAT64, "price", FieldType.DECIMAL,
                        "name", FieldType.STRING, "flag", FieldType.BOOL));
        assertTrue(expr.evalBoolean(FieldMap.builder()
                .float64("px", 2.5).decimal("price", new BigDecimal("2.00")).string("name", "X")
                .bool("flag", true).build()));
    }

    @Test
    void mapsDecimalToDoubleForArithmetic() {
        final CelExpression expr = CelExpression.compile("price * 2.0", Map.of("price", FieldType.DECIMAL));
        assertEquals(5.0, expr.eval(FieldMap.builder().decimal("price", new BigDecimal("2.50")).build()));
    }

    @Test
    void absentColumnsBindToTheirTypeZero() {
        final CelExpression expr = CelExpression.compile(
                "i == 0 && f == 0.0 && d == 0.0 && s == '' && !b",
                Map.of("i", FieldType.INT64, "f", FieldType.FLOAT64, "d", FieldType.DECIMAL,
                        "s", FieldType.STRING, "b", FieldType.BOOL));
        assertTrue(expr.evalBoolean(FieldMap.empty()), "a missing column evaluates as its type's zero");
    }

    @Test
    void compilesWhenAnUnsupportedColumnIsNotReferenced() {
        // A timestamp/bytes/enum column no longer poisons an expression that doesn't reference it — it just
        // isn't declared as a variable — so a filter/derive over a realistic source table compiles.
        assertEquals(CelExpression.ResultKind.BOOL,
                CelExpression.compile("true", Map.of("t", FieldType.TIMESTAMP)).resultKind());
        assertEquals(CelExpression.ResultKind.INT,
                CelExpression.compile("qty * 2", Map.of("qty", FieldType.INT64,
                        "ts", FieldType.TIMESTAMP, "blob", FieldType.BYTES, "kind", FieldType.ENUM))
                        .resultKind());
    }

    @Test
    void rejectsAReferencedUnsupportedColumn() {
        // Referencing an unsupported-type column is still rejected: it isn't declared, so the CEL type-check
        // fails it as an undeclared reference.
        assertThrows(IllegalArgumentException.class,
                () -> CelExpression.compile("t > 0", Map.of("t", FieldType.TIMESTAMP)));
    }

    @Test
    void rejectsAnInvalidExpression() {
        assertThrows(IllegalArgumentException.class,
                () -> CelExpression.compile("qty +", Map.of("qty", FieldType.INT64)));
    }

    @Test
    void surfacesARuntimeEvaluationFailure() {
        final CelExpression expr =
                CelExpression.compile("qty / z", Map.of("qty", FieldType.INT64, "z", FieldType.INT64));
        assertThrows(IllegalStateException.class,
                () -> expr.eval(FieldMap.builder().int64("qty", 10).int64("z", 0).build()));
    }

    @Test
    void evalBooleanRejectsANonBooleanResult() {
        final CelExpression expr = CelExpression.compile("qty * 2", Map.of("qty", FieldType.INT64));
        assertThrows(IllegalStateException.class,
                () -> expr.evalBoolean(FieldMap.builder().int64("qty", 5).build()));
    }

    @Test
    void requiresAnExplicitCastForMixedNumericArithmetic() {
        final Map<String, FieldType> schema = Map.of("qty", FieldType.INT64, "last", FieldType.FLOAT64);
        // CEL has no int*double overload: the bare form does not compile.
        assertThrows(IllegalArgumentException.class, () -> CelExpression.compile("qty * last", schema));
        // The explicit conversion works (the form the position-summary uses).
        final CelExpression ok = CelExpression.compile("double(qty) * last", schema);
        assertEquals(10.0, ok.eval(FieldMap.builder().int64("qty", 5).float64("last", 2.0).build()));
    }

    @Test
    void rejectsAnExpressionOverTheLengthCap() {
        assertThrows(IllegalArgumentException.class,
                () -> CelExpression.compile("x".repeat(CelExpression.MAX_EXPRESSION_LENGTH + 1), Map.of()));
    }

    @Test
    void rejectsAColumnIdThatIsNotACelIdentifier() {
        assertThrows(IllegalArgumentException.class,
                () -> CelExpression.compile("true", Map.of("bid-price", FieldType.FLOAT64)));
    }

    @Test
    void rejectsAColumnIdThatIsAReservedCelWord() {
        for (final String reserved : new String[] {"true", "false", "null", "in"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> CelExpression.compile("1 == 1", Map.of(reserved, FieldType.INT64)),
                    "reserved word '" + reserved + "' must be rejected as a column id");
        }
    }

    @Test
    void surfacesAMistypedBindingWithColumnContext() {
        final CelExpression expr = CelExpression.compile("qty != 0", Map.of("qty", FieldType.INT64));
        final FieldMap badRow = FieldMap.builder().put("qty", "not-a-long").build();
        final IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> expr.evalBoolean(badRow));
        assertTrue(error.getMessage().contains("qty"), "the error names the offending column");
    }

    @Test
    void rejectsADecimalOutOfDoubleRange() {
        final CelExpression expr = CelExpression.compile("price > 0.0", Map.of("price", FieldType.DECIMAL));
        assertThrows(IllegalStateException.class,
                () -> expr.evalBoolean(FieldMap.builder().decimal("price", new BigDecimal("1e10000")).build()));
    }
}
