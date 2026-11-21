/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Range-selection across an unloaded anchor (#53 slice 2): the order-tree key-span query, resolving both
 * anchors by key and returning the inclusive span in sorted order, with fail-closed unresolved/truncated.
 */
class ViewInstanceRangeTest {

    private static final int MAX_KEYS = 100;
    private static final long MAX_BYTES = 1_000_000;

    private MaterializedTable table;

    @BeforeEach
    void setUp() {
        table = new MaterializedTable("t");
    }

    /** Add a row keyed {@code key} with string column {@code sym} + int secondary {@code n}. */
    private void row(final String key, final String sym, final long n) {
        table.apply(new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("sym", sym).int64("n", n).build()));
    }

    private ViewInstance view(final List<SortKey> sort) {
        return (ViewInstance) table.createView(RowFilter.all(), sort, Viewport.of(0, 100), new WindowModel());
    }

    private ViewInstance abcdView() {
        row("a", "AAL", 30);
        row("b", "AAPL", 10);
        row("c", "MSFT", 20);
        row("d", "TSLA", 40);
        return view(List.of(SortKey.asc("sym"))); // sym order: a(0), b(1), c(2), d(3)
    }

    @Test
    void returnsTheInclusiveKeySpanInSortedOrder() {
        final ViewInstance v = abcdView();
        assertEquals(RangeResult.of(List.of("a", "b", "c"), 3), v.range("a", "c", MAX_KEYS, MAX_BYTES));
    }

    @Test
    void anchorAfterTargetGivesTheSameSpan() {
        final ViewInstance v = abcdView();
        final RangeResult r = v.range("c", "a", MAX_KEYS, MAX_BYTES); // anchor c(2) .. target a(0)
        assertTrue(r.resolved());
        assertFalse(r.truncated());
        assertEquals(List.of("a", "b", "c"), r.keys());
        assertEquals(3, r.spanCount());
    }

    @Test
    void singleRowWhenAnchorEqualsTarget() {
        final ViewInstance v = abcdView();
        assertEquals(RangeResult.of(List.of("b"), 1), v.range("b", "b", MAX_KEYS, MAX_BYTES));
    }

    @Test
    void descReturnsTheSpanInTheReversedOrder() {
        row("a", "AAL", 1);
        row("b", "AAPL", 1);
        row("c", "MSFT", 1);
        row("d", "TSLA", 1);
        final ViewInstance v = view(List.of(SortKey.desc("sym"))); // TSLA d(0), MSFT c(1), AAPL b(2), AAL a(3)
        assertEquals(List.of("d", "c", "b"), v.range("d", "b", MAX_KEYS, MAX_BYTES).keys());
    }

    @Test
    void worksForANonStringSortColumn() {
        // Range is index-based, not value-prefix-based, so it answers any comparable sort (unlike LOCATE).
        abcdView(); // seed a,b,c,d (the sym-sorted view it returns is unused here)
        final ViewInstance byN = view(List.of(SortKey.asc("n"))); // n: b=10(0), c=20(1), a=30(2), d=40(3)
        assertEquals(List.of("b", "c", "a"), byN.range("b", "a", MAX_KEYS, MAX_BYTES).keys());
    }

    @Test
    void unresolvedWhenAnAnchorIsNotInTheView() {
        final ViewInstance v = abcdView();
        assertEquals(RangeResult.unresolved(), v.range("a", "missing", MAX_KEYS, MAX_BYTES));
        assertEquals(RangeResult.unresolved(), v.range("missing", "a", MAX_KEYS, MAX_BYTES));
    }

    @Test
    void truncatedWhenTheSpanExceedsTheKeyCap() {
        final ViewInstance v = abcdView();
        // span a(0)..d(3) = 4 rows > maxKeys 2 → truncated, no keys, span carried for a notice.
        final RangeResult r = v.range("a", "d", 2, MAX_BYTES);
        assertEquals(RangeResult.truncated(4), r);
        assertTrue(r.keys().isEmpty());
    }

    @Test
    void truncatedWhenTheKeyBytesExceedTheBudget() {
        final ViewInstance v = abcdView();
        // keys a,b,c,d are 1 byte each; a budget of 2 bytes is exceeded on the 3rd key.
        assertEquals(RangeResult.truncated(4), v.range("a", "d", MAX_KEYS, 2));
    }

    @Test
    void theKeyByteBudgetCountsUtf8BytesNotChars() {
        // Keys "é" and "ë" are 1 char but 2 UTF-8 bytes each. A 3-byte budget truncates on the 2nd key
        // (2 + 2 = 4 > 3); a char count (1 + 1 = 2) would not — proving the budget uses UTF-8 byte length.
        row("é", "A", 1);
        row("ë", "B", 2);
        final ViewInstance v = view(List.of(SortKey.asc("sym"))); // é(0), ë(1)
        assertEquals(RangeResult.truncated(2), v.range("é", "ë", MAX_KEYS, 3));
    }
}
