/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.FilterSpec.Clause;
import com.soliscode.webui.view.FilterSpec.Op;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowFiltersTest {

    private static final Map<String, FieldType> SCHEMA = Map.of(
            "symbol", FieldType.STRING,
            "side", FieldType.ENUM,
            "qty", FieldType.INT64,
            "ratio", FieldType.FLOAT64,
            "price", FieldType.DECIMAL,
            "ts", FieldType.TIMESTAMP,
            "active", FieldType.BOOL,
            "blob", FieldType.BYTES);

    private static final RecordKey KEY = RecordKey.of("k");

    private static FilterSpec spec(final Clause... clauses) {
        return new FilterSpec(List.of(clauses));
    }

    private static Clause clause(final String column, final Op op, final String... values) {
        return new Clause(column, op, List.of(values));
    }

    private static RowFilter compile(final Clause... clauses) {
        return RowFilters.compile(spec(clauses), SCHEMA);
    }

    private static boolean test(final RowFilter filter, final FieldMap row) {
        return filter.test(KEY, row);
    }

    private static FieldMap row() {
        return FieldMap.builder()
                .string("symbol", "AAPL")
                .string("side", "BUY")
                .int64("qty", 100L)
                .float64("ratio", 1.5)
                .decimal("price", new BigDecimal("187.40"))
                .int64("ts", 1_700_000_000_000_000L)
                .bool("active", true)
                .build();
    }

    @Test
    void emptyFilterAdmitsAll() {
        final RowFilter filter = RowFilters.compile(FilterSpec.none(), SCHEMA);
        assertTrue(test(filter, row()));
        assertTrue(test(filter, FieldMap.builder().build()));
    }

    @Test
    void textContainsEqNeqIn() {
        assertTrue(test(compile(clause("symbol", Op.CONTAINS, "AP")), row()));
        assertFalse(test(compile(clause("symbol", Op.CONTAINS, "ZZ")), row()));
        assertTrue(test(compile(clause("symbol", Op.EQ, "AAPL")), row()));
        assertFalse(test(compile(clause("symbol", Op.EQ, "MSFT")), row()));
        assertTrue(test(compile(clause("symbol", Op.NEQ, "MSFT")), row()));
        assertTrue(test(compile(clause("side", Op.IN, "BUY", "SELL")), row()));
        assertFalse(test(compile(clause("side", Op.IN, "SELL")), row()));
    }

    @Test
    void textClauseExcludesMissingValue() {
        final FieldMap noSymbol = FieldMap.builder().string("side", "BUY").build();
        assertFalse(test(compile(clause("symbol", Op.CONTAINS, "A")), noSymbol));
        assertFalse(test(compile(clause("symbol", Op.EQ, "AAPL")), noSymbol));
        assertFalse(test(compile(clause("symbol", Op.NEQ, "AAPL")), noSymbol)); // fail-closed: missing != excluded
        assertFalse(test(compile(clause("symbol", Op.IN, "AAPL")), noSymbol));
    }

    @Test
    void textRejectsComparisonOperators() {
        assertThrows(FilterCompileException.class, () -> compile(clause("symbol", Op.LT, "A")));
    }

    @Test
    void integerComparisonsAndIn() {
        assertTrue(test(compile(clause("qty", Op.GTE, "100")), row()));
        assertTrue(test(compile(clause("qty", Op.GT, "99")), row()));
        assertFalse(test(compile(clause("qty", Op.GT, "100")), row()));
        assertTrue(test(compile(clause("qty", Op.LTE, "100")), row()));
        assertTrue(test(compile(clause("qty", Op.LT, "101")), row()));
        assertTrue(test(compile(clause("qty", Op.EQ, "100")), row()));
        assertTrue(test(compile(clause("qty", Op.NEQ, "5")), row()));
        assertTrue(test(compile(clause("qty", Op.IN, "5", "100")), row()));
        assertFalse(test(compile(clause("qty", Op.IN, "5", "6")), row()));
        assertFalse(test(compile(clause("qty", Op.GT, "1")), FieldMap.builder().build())); // missing excluded
    }

    @Test
    void timestampComparesAsLong() {
        assertTrue(test(compile(clause("ts", Op.LT, "1700000000000001")), row()));
        assertFalse(test(compile(clause("ts", Op.GT, "1700000000000001")), row()));
    }

    @Test
    void floatComparisons() {
        assertTrue(test(compile(clause("ratio", Op.GT, "1.0")), row()));
        assertFalse(test(compile(clause("ratio", Op.GT, "2.0")), row()));
    }

    @Test
    void decimalCompareIsExactAndScaleInsensitive() {
        assertTrue(test(compile(clause("price", Op.EQ, "187.4")), row())); // 187.40 compareTo 187.4 == 0
        assertTrue(test(compile(clause("price", Op.GTE, "187.40")), row()));
        assertFalse(test(compile(clause("price", Op.GT, "187.40")), row()));
        assertTrue(test(compile(clause("price", Op.LT, "200")), row()));
    }

    @Test
    void boolEqNeq() {
        assertTrue(test(compile(clause("active", Op.EQ, "true")), row()));
        assertFalse(test(compile(clause("active", Op.NEQ, "true")), row()));
        assertFalse(test(compile(clause("active", Op.EQ, "true")), FieldMap.builder().build()));
    }

    @Test
    void boolRejectsNonEqualityOperators() {
        assertThrows(FilterCompileException.class, () -> compile(clause("active", Op.GT, "true")));
        assertThrows(FilterCompileException.class, () -> compile(clause("active", Op.EQ, "yes")));
    }

    @Test
    void anyOfGroupIsOred() {
        final RowFilter filter = RowFilters.compile(new FilterSpec(List.of(),
                List.of(clause("symbol", Op.CONTAINS, "AAP"), clause("side", Op.EQ, "SELL"))), SCHEMA);
        assertTrue(test(filter, row())); // symbol AAPL contains AAP (side is BUY, but it's an OR)
        assertFalse(test(filter, FieldMap.builder().string("symbol", "MSFT").string("side", "BUY").build()));
    }

    @Test
    void andClausesIntersectTheOrGroup() {
        final RowFilter filter = RowFilters.compile(new FilterSpec(
                List.of(clause("qty", Op.GTE, "100")), List.of(clause("symbol", Op.CONTAINS, "AAP"))), SCHEMA);
        assertTrue(test(filter, row())); // qty 100 ≥ 100 AND symbol contains AAP
        assertFalse(test(filter, FieldMap.builder().string("symbol", "AAPL").int64("qty", 5L).build())); // AND fails
        assertFalse(test(filter, FieldMap.builder().string("symbol", "MSFT").int64("qty", 200L).build())); // OR fails
    }

    @Test
    void combinedClauseAndAnyOfCapIsEnforced() {
        final List<Clause> many = IntStream.range(0, RowFilters.MAX_CLAUSES)
                .mapToObj(i -> clause("qty", Op.GT, "0")).collect(Collectors.toList());
        assertThrows(FilterCompileException.class, () -> RowFilters.compile(
                new FilterSpec(many, List.of(clause("symbol", Op.CONTAINS, "x"))), SCHEMA));
    }

    @Test
    void clausesAreAnded() {
        final RowFilter filter = compile(
                clause("symbol", Op.CONTAINS, "AAP"),
                clause("price", Op.GTE, "100"),
                clause("qty", Op.GT, "50"));
        assertTrue(test(filter, row()));
        assertFalse(test(filter, FieldMap.builder()
                .string("symbol", "AAPL").decimal("price", new BigDecimal("50")).int64("qty", 100L).build()));
    }

    @Test
    void malformedCarrierFailsClosedWithoutThrowing() {
        final FieldMap wrong = FieldMap.builder()
                .int64("symbol", 5L) // a STRING column holding a Long
                .string("qty", "100") // an INT64 column holding a String
                .string("active", "true") // a BOOL column holding a String
                .build();
        assertFalse(test(compile(clause("symbol", Op.EQ, "5")), wrong));
        assertFalse(test(compile(clause("symbol", Op.CONTAINS, "5")), wrong));
        assertFalse(test(compile(clause("qty", Op.GT, "1")), wrong));
        assertFalse(test(compile(clause("active", Op.EQ, "true")), wrong));
    }

    @Test
    void nanFloatRowIsExcludedFromComparisons() {
        final FieldMap nan = FieldMap.builder().float64("ratio", Double.NaN).build();
        assertFalse(test(compile(clause("ratio", Op.GT, "0")), nan));
        assertFalse(test(compile(clause("ratio", Op.LT, "0")), nan));
        assertFalse(test(compile(clause("ratio", Op.EQ, "0")), nan));
    }

    @Test
    void exactMaximaAreAccepted() {
        final List<String> maxIn = IntStream.range(0, RowFilters.MAX_IN_VALUES)
                .mapToObj(Integer::toString).collect(Collectors.toList());
        RowFilters.compile(spec(new Clause("qty", Op.IN, maxIn)), SCHEMA);
        RowFilters.compile(spec(clause("symbol", Op.EQ, "x".repeat(RowFilters.MAX_VALUE_LENGTH))), SCHEMA);
        final List<Clause> maxClauses = IntStream.range(0, RowFilters.MAX_CLAUSES)
                .mapToObj(i -> clause("qty", Op.GT, "0")).collect(Collectors.toList());
        RowFilters.compile(new FilterSpec(maxClauses), SCHEMA);
    }

    @Test
    void unknownColumnRejected() {
        assertThrows(FilterCompileException.class, () -> compile(clause("nope", Op.EQ, "x")));
    }

    @Test
    void bytesColumnRejected() {
        assertThrows(FilterCompileException.class, () -> compile(clause("blob", Op.EQ, "x")));
    }

    @Test
    void badValuesRejected() {
        assertThrows(FilterCompileException.class, () -> compile(clause("qty", Op.EQ, "abc")));
        assertThrows(FilterCompileException.class, () -> compile(clause("ratio", Op.EQ, "NaN")));
        assertThrows(FilterCompileException.class, () -> compile(clause("ratio", Op.EQ, "x")));
        assertThrows(FilterCompileException.class, () -> compile(clause("price", Op.EQ, "1.2.3")));
    }

    @Test
    void arityAndCaps() {
        assertThrows(FilterCompileException.class, () -> compile(new Clause("qty", Op.EQ, List.of())));
        // a scalar operator must take exactly one value
        assertThrows(FilterCompileException.class, () -> compile(clause("qty", Op.EQ, "1", "2")));
        final List<String> tooMany = IntStream.range(0, RowFilters.MAX_IN_VALUES + 1)
                .mapToObj(Integer::toString).collect(Collectors.toList());
        assertThrows(FilterCompileException.class, () -> compile(new Clause("qty", Op.IN, tooMany)));
        final String huge = "x".repeat(RowFilters.MAX_VALUE_LENGTH + 1);
        assertThrows(FilterCompileException.class, () -> compile(clause("symbol", Op.EQ, huge)));
        final List<Clause> many = IntStream.range(0, RowFilters.MAX_CLAUSES + 1)
                .mapToObj(i -> clause("qty", Op.GT, "0")).collect(Collectors.toList());
        assertThrows(FilterCompileException.class, () -> RowFilters.compile(new FilterSpec(many), SCHEMA));
    }
}
