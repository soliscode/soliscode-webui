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
    void rejectsAnUnsupportedColumnType() {
        assertThrows(IllegalArgumentException.class,
                () -> CelExpression.compile("true", Map.of("t", FieldType.TIMESTAMP)));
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
}
