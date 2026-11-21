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

/** Full-table type-ahead locate (#53): the order-tree prefix-block search, across ASC/DESC/ties/nulls. */
class ViewInstanceLocateTest {

    private MaterializedTable table;

    @BeforeEach
    void setUp() {
        table = new MaterializedTable("t");
    }

    /** Add a row keyed {@code key} with string column {@code sym} + int secondary {@code n}. */
    private void row(final String key, final String sym, final long n) {
        final FieldMap.Builder b = FieldMap.builder().int64("n", n);
        if (sym != null) {
            b.string("sym", sym);
        }
        table.apply(new RecordDelta.Upsert(RecordKey.of(key), b.build()));
    }

    private ViewInstance view(final List<SortKey> sort) {
        return (ViewInstance) table.createView(RowFilter.all(), sort, Viewport.of(0, 100), new WindowModel());
    }

    @Test
    void ascFindsTheFirstMatchAndCyclesForwardThenWraps() {
        row("k1", "AAL", 1);
        row("k2", "AAPL", 1);
        row("k3", "MSFT", 1);
        final ViewInstance v = view(List.of(SortKey.asc("sym"))); // order: AAL(0), AAPL(1), MSFT(2)

        // fromIndex 0 (a new prefix, search from the top) → the first match, AAL at 0.
        assertEquals(new LocateResult(true, 0, "k1"), v.locatePrefix("sym", "AA", 0, true));
        // cycle: fromIndex 1 (past AAL) → AAPL at 1.
        assertEquals(new LocateResult(true, 1, "k2"), v.locatePrefix("sym", "AA", 1, true));
        // cycle past the last match (fromIndex 2 = MSFT, outside the block) → wraps to AAL at 0.
        assertEquals(new LocateResult(true, 0, "k1"), v.locatePrefix("sym", "AA", 2, true));
    }

    @Test
    void backwardCyclesAndWrapsToTheBlockEnd() {
        row("k0", "A", 1); // a non-matching row BEFORE the block so lo > 0
        row("k1", "AAL", 1);
        row("k2", "AAPL", 1);
        final ViewInstance v = view(List.of(SortKey.asc("sym"))); // A(0), AAL(1), AAPL(2); block [1,3)

        assertEquals(new LocateResult(true, 2, "k2"), v.locatePrefix("sym", "AA", 2, false)); // at fromIndex
        // backward from the block start (fromIndex 1) → wraps to the last match AAPL at 2.
        assertEquals(new LocateResult(true, 2, "k2"), v.locatePrefix("sym", "AA", 0, false));
    }

    @Test
    void descLocatesWithinTheReversedOrder() {
        row("k1", "AAL", 1);
        row("k2", "AAPL", 1);
        row("k3", "MSFT", 1);
        final ViewInstance v = view(List.of(SortKey.desc("sym"))); // MSFT(0), AAPL(1), AAL(2); block [1,3)

        // fromIndex 0 (MSFT, outside the block) forward → the block start AAPL at 1.
        assertEquals(new LocateResult(true, 1, "k2"), v.locatePrefix("sym", "AA", 0, true));
        assertEquals(new LocateResult(true, 2, "k1"), v.locatePrefix("sym", "AA", 2, true)); // AAL at 2
    }

    @Test
    void blocksBySecondarySortAndKeyTiebreakInOrder() {
        // Same primary sym; the block orders by the secondary sort key, then by record key.
        row("kb", "AA", 2);
        row("ka", "AA", 1);
        row("kc", "AA", 1); // ties ka on (sym, n) → key tiebreak ka < kc
        final ViewInstance v = view(List.of(SortKey.asc("sym"), SortKey.asc("n")));
        // order: (AA,1,ka)(0), (AA,1,kc)(1), (AA,2,kb)(2)
        assertEquals(new LocateResult(true, 0, "ka"), v.locatePrefix("sym", "AA", 0, true));
        assertEquals(new LocateResult(true, 1, "kc"), v.locatePrefix("sym", "AA", 1, true));
        assertEquals(new LocateResult(true, 2, "kb"), v.locatePrefix("sym", "AA", 2, true));
    }

    @Test
    void nullValuedRowsAreSkipped() {
        row("kn", null, 1); // no sym → sorts first (ASC), never in a prefix block
        row("k1", "AAL", 1);
        final ViewInstance v = view(List.of(SortKey.asc("sym"))); // null(0), AAL(1)
        assertEquals(new LocateResult(true, 1, "k1"), v.locatePrefix("sym", "AA", 0, true));
    }

    @Test
    void unanswerableQueriesReturnNotFound() {
        row("k1", "AAL", 1);
        row("k2", "MSFT", 1);
        final ViewInstance v = view(List.of(SortKey.asc("sym")));

        assertFalse(v.locatePrefix("sym", "ZZ", 0, true).found(), "no matching row");
        assertFalse(v.locatePrefix("n", "AA", 0, true).found(), "not the primary sort column");
        assertFalse(v.locatePrefix("sym", "", 0, true).found(), "empty prefix");

        // A non-string primary sort column is not answerable by a string prefix.
        final ViewInstance byInt = view(List.of(SortKey.asc("n")));
        assertFalse(byInt.locatePrefix("n", "1", 0, true).found(), "non-string sort column");

        // An empty view.
        final SubscriptionView empty = new MaterializedTable("e")
                .createView(RowFilter.all(), List.of(SortKey.asc("sym")), Viewport.of(0, 10), new WindowModel());
        assertFalse(empty.locatePrefix("sym", "AA", 0, true).found(), "empty view");
    }

    @Test
    void matchesAreCaseSensitiveOnTheRawValue() {
        row("k1", "AAPL", 1);
        final ViewInstance v = view(List.of(SortKey.asc("sym")));
        assertTrue(v.locatePrefix("sym", "AA", 0, true).found(), "exact case matches");
        assertFalse(v.locatePrefix("sym", "aa", 0, true).found(), "lower-case does not (case-sensitive raw)");
    }
}
