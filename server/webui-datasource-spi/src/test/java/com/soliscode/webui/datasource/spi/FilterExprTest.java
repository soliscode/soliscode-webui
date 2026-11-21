/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The typed filter AST and its row evaluator: comparisons, numeric/string ordering, and combinators. */
class FilterExprTest {

    private static FieldMap row() {
        return FieldMap.builder().int64("qty", 10).float64("px", 2.5)
                .decimal("amt", new BigDecimal("2.00")).string("sym", "M").build();
    }

    @Test
    void equalityComparesByValue() {
        assertTrue(new FilterExpr.Compare("qty", FilterExpr.Op.EQ, 10L).evaluate(row()));
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.EQ, 9L).evaluate(row()));
        assertTrue(new FilterExpr.Compare("qty", FilterExpr.Op.NE, 9L).evaluate(row()));
        // byte[] columns compare by content, not identity
        final FieldMap blob = FieldMap.builder().put("b", new byte[] {1, 2}).build();
        assertTrue(new FilterExpr.Compare("b", FilterExpr.Op.EQ, new byte[] {1, 2}).evaluate(blob));
        assertTrue(new FilterExpr.Compare("b", FilterExpr.Op.NE, new byte[] {9}).evaluate(blob));
    }

    @Test
    void aNullOperandMatchesNothing() {
        // SQL three-valued logic: an absent column (or null literal) is unknown ⇒ no match for any op
        assertFalse(new FilterExpr.Compare("missing", FilterExpr.Op.EQ, null).evaluate(row()));
        assertFalse(new FilterExpr.Compare("missing", FilterExpr.Op.NE, 1L).evaluate(row()));
        assertFalse(new FilterExpr.Compare("missing", FilterExpr.Op.GT, 0L).evaluate(row()));
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.EQ, null).evaluate(row()));
    }

    @Test
    void ordersNumbersAcrossLongDoubleAndDecimal() {
        assertTrue(new FilterExpr.Compare("qty", FilterExpr.Op.GT, 5L).evaluate(row()));
        assertTrue(new FilterExpr.Compare("qty", FilterExpr.Op.GTE, 10).evaluate(row()));   // Integer literal
        assertTrue(new FilterExpr.Compare("px", FilterExpr.Op.LT, 3.0).evaluate(row()));
        assertTrue(new FilterExpr.Compare("px", FilterExpr.Op.LTE, 2.5).evaluate(row()));
        assertTrue(new FilterExpr.Compare("amt", FilterExpr.Op.GTE, new BigDecimal("2.0")).evaluate(row()));
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.LT, 5L).evaluate(row()));
    }

    /** Each operator answers false as well as true: at, below and above the row's value. */
    @Test
    void eachOperatorIsFalseWhereItsComparisonFails() {
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.NE, 10L).evaluate(row()));
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.LTE, 9L).evaluate(row()));
        assertTrue(new FilterExpr.Compare("qty", FilterExpr.Op.LTE, 10L).evaluate(row()));
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.GT, 10L).evaluate(row()));
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.GTE, 11L).evaluate(row()));
        assertTrue(new FilterExpr.Compare("qty", FilterExpr.Op.GTE, 9L).evaluate(row()));
    }

    /** A byte[] column equals only a byte[] literal of the same content, never another carrier. */
    @Test
    void aByteArrayColumnIsNotEqualToANonArrayLiteral() {
        final FieldMap blob = FieldMap.builder().put("b", new byte[] {1, 2}).build();
        assertFalse(new FilterExpr.Compare("b", FilterExpr.Op.EQ, "ab").evaluate(blob));
        assertTrue(new FilterExpr.Compare("b", FilterExpr.Op.NE, 1L).evaluate(blob));
        assertFalse(new FilterExpr.Compare("qty", FilterExpr.Op.EQ, new byte[] {10}).evaluate(row()));
    }

    @Test
    void ordersStringsLexicographically() {
        assertTrue(new FilterExpr.Compare("sym", FilterExpr.Op.GT, "A").evaluate(row()));
        assertFalse(new FilterExpr.Compare("sym", FilterExpr.Op.LT, "A").evaluate(row()));
    }

    @Test
    void andRequiresAllOrRequiresAny() {
        final FilterExpr both = new FilterExpr.And(List.of(
                new FilterExpr.Compare("qty", FilterExpr.Op.GT, 5L),
                new FilterExpr.Compare("sym", FilterExpr.Op.EQ, "M")));
        assertTrue(both.evaluate(row()));
        final FilterExpr either = new FilterExpr.Or(List.of(
                new FilterExpr.Compare("qty", FilterExpr.Op.LT, 5L),
                new FilterExpr.Compare("sym", FilterExpr.Op.EQ, "M")));
        assertTrue(either.evaluate(row()));
        assertFalse(new FilterExpr.Or(List.of(
                new FilterExpr.Compare("qty", FilterExpr.Op.LT, 5L))).evaluate(row()));
        // vacuous truth / falsity of empty combinators
        assertTrue(new FilterExpr.And(List.of()).evaluate(row()));
        assertFalse(new FilterExpr.Or(List.of()).evaluate(row()));
    }

    @Test
    void orderingANonNumberLiteralAgainstANumberFails() {
        assertThrows(IllegalArgumentException.class,
                () -> new FilterExpr.Compare("qty", FilterExpr.Op.GT, "oops").evaluate(row()));
    }

    @Test
    void compareRejectsABlankColumn() {
        assertThrows(IllegalArgumentException.class,
                () -> new FilterExpr.Compare(" ", FilterExpr.Op.EQ, 1L));
    }
}
