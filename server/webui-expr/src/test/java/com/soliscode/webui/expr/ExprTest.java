/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java evaluator's arms one by one (ADR-0055 D3). The shared vectors pin parity with the TS evaluator;
 * this covers the operator matrix and error paths a vector would spell out at great length.
 */
class ExprTest {

    private static final Map<String, Object> CTX = Map.of(
            "n", 2.0,
            "s", "b",
            "xs", List.of(1.0, 2.0),
            "rec", Map.of("a", 1.0),
            "nan", Double.NaN,
            "nested", Map.of("a", Map.of("b", 1.0)));

    private static Object eval(final String src) {
        return Expr.compile(src).eval(CTX);
    }

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(delimiterString = " => ", quoteCharacter = '"', value = {
        "1 < 2 => true", "2 < 1 => false", "1 <= 1 => true", "2 <= 1 => false",
        "2 > 1 => true", "1 > 2 => false", "1 >= 1 => true", "1 >= 2 => false",
        "'a' < 'b' => true", "'a' <= 'a' => true", "'b' > 'a' => true", "'a' >= 'b' => false",
        "nan < 1 => false", "nan <= 1 => false", "nan > 1 => false", "nan >= 1 => false",
        "-0 < 0 => false", "-0 >= 0 => true",
        "1 != 2 => true", "'a' != 'a' => false", "true == true => true", "null == null => true",
        "[1] == [1, 2] => false", "[1, 'a'] == [1, 'b'] => false", "rec == rec => true", "1 == '1' => false",
        "'b' in 'abc' => true", "1 in 'abc' => false", "'a' in rec => true", "'z' in rec => false",
        "3 in xs => false", "!0 => true", "!'' => true", "![] => true", "!rec => false", "!null => true",
        "!missing => true", "!xs => false", "!nan => true",
        "has(xs[1]) => true", "has(xs[2]) => false", "has(xs['a']) => false", "has(rec['a']) => true",
        "has(n.x) => false", "has(n[0]) => false",
        "true && true => true", "true && false => false", "false || true => true", "false || false => false",
        "1 <= 2 => true", "2 >= 1 => true", "1 > 1 => false", "'b' >= 'a' => true", "'a' <= 'b' => true",
        "[1] == 1 => false", "'z' in 'abc' => false", "!'x' => false", "has(xs[1/0]) => false",
        "nested.a.b == 1 => true"
    })
    void operators(final String src, final boolean expected) {
        assertEquals(expected, eval(src));
    }

    @Test
    void arithmetic() {
        assertEquals(6.0, eval("n * 3"));
        assertEquals(1.0, eval("n / 2"));
        assertEquals(0.0, eval("n - 2"));
        assertEquals(4.0, eval("n + 2"));
        assertEquals(-2.0, eval("-n"));
        assertEquals(2.0, eval("size(xs)"));
        assertEquals(1.0, eval("size(rec)"));
    }

    @Test
    void readsAndIndexes() {
        assertEquals(1.0, eval("xs[0]"));
        assertSame(Expr.UNDEFINED, eval("xs[0.5]"));
        assertSame(Expr.UNDEFINED, eval("xs['a']"));
        assertSame(Expr.UNDEFINED, eval("xs[-1]"));
        assertEquals(1.0, eval("rec['a']"));
        assertSame(Expr.UNDEFINED, eval("rec.constructor"));
        assertSame(Expr.UNDEFINED, eval("missing"));
        assertNull(eval("null"));
        assertEquals(List.of(1.0, "a"), eval("[1, 'a']"));
        assertEquals("ok", Expr.compile("'ok'").source().replace("'", ""));
        assertEquals("undefined", Expr.UNDEFINED.toString());
    }

    @ParameterizedTest(name = "{0} is a type error")
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "n.x", "n[0]", "size(n)", "size(null)", "1 < 'a'", "'a' - 1", "1 + 'a'", "-'a'",
        "1 in 2", "1 in rec", "rec[1]", "has(rec[1])", "size(missing)", "true * 2", "null < 1",
        "missing.x", "[1] < [2]", "[1] - 1", "rec - 1", "'a' + 1", "'a' < 1"
    })
    void typeErrors(final String src) {
        final Expr expr = Expr.compile(src);
        assertThrows(ExprRuntimeException.class, () -> expr.eval(CTX));
        assertFalse(expr.bool(CTX));
    }

    @Test
    void theBudgetGuardsReadsAndConcatenation() {
        final String big = "a".repeat(Expr.BUDGET_LIMIT + 1);
        final Map<String, Object> ctx = Map.of("params", Map.of("note", big), "root", big,
                "rec", Map.of("k", big));
        assertEquals("params.note",
                assertThrows(ExprBudgetException.class, () -> Expr.compileBudgeted("params.note").eval(ctx))
                        .readAs());
        assertNull(assertThrows(ExprBudgetException.class, () -> Expr.compileBudgeted("root").eval(ctx))
                .readAs());
        assertNull(assertThrows(ExprBudgetException.class, () -> Expr.compileBudgeted("rec['k']").eval(ctx))
                .readAs());
        assertTrue(Expr.compileBudgeted("size(params) == 1").bool(ctx));
        assertTrue(Expr.compileBudgeted("size(legs) == 2").bool(Map.of("legs", List.of("a", "b"))));
        assertEquals(big, Expr.compile("params.note").eval(ctx));
        assertEquals("ab", Expr.compileBudgeted("'a' + 'b'").eval(Map.of()));
    }
}
