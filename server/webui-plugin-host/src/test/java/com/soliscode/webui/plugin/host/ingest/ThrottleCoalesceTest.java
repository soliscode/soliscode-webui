/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@link ThrottlingListener#coalesce}, one case per pending/incoming pair: a full row, a delete and a
 * clear supersede whatever was pending, and a patch merges onto a pending row or patch, starts a fresh
 * row over a pending delete, and stands alone over a pending clear.
 */
class ThrottleCoalesceTest {

    private static final RecordKey KEY = RecordKey.of("k");
    private static final FieldMap AB = FieldMap.builder().int64("a", 1).int64("b", 2).build();
    private static final FieldMap B9 = FieldMap.builder().int64("b", 9).build();
    private static final FieldMap A1B9 = FieldMap.builder().int64("a", 1).int64("b", 9).build();

    private static final RecordDelta UPSERT = new RecordDelta.Upsert(KEY, AB);
    private static final RecordDelta PATCH = new RecordDelta.Patch(KEY, AB);
    private static final RecordDelta DELETE = new RecordDelta.Delete(KEY);
    private static final RecordDelta CLEAR = new RecordDelta.Clear();

    @Test
    void anIncomingRowDeleteOrClearSupersedesWhateverWasPending() {
        final RecordDelta row = new RecordDelta.Upsert(KEY, B9);
        for (final RecordDelta pending : new RecordDelta[] {UPSERT, PATCH, DELETE, CLEAR}) {
            assertSame(row, ThrottlingListener.coalesce(pending, row), "row over " + pending);
            assertSame(DELETE, ThrottlingListener.coalesce(pending, DELETE), "delete over " + pending);
            assertSame(CLEAR, ThrottlingListener.coalesce(pending, CLEAR), "clear over " + pending);
        }
    }

    @Test
    void aPatchMergesOntoAPendingRowAndStaysARow() {
        assertEquals(new RecordDelta.Upsert(KEY, A1B9),
                ThrottlingListener.coalesce(UPSERT, new RecordDelta.Patch(KEY, B9)));
    }

    @Test
    void aPatchMergesOntoAPendingPatchAndStaysAPatch() {
        assertEquals(new RecordDelta.Patch(KEY, A1B9),
                ThrottlingListener.coalesce(PATCH, new RecordDelta.Patch(KEY, B9)));
    }

    @Test
    void aPatchOverAPendingDeleteStartsAFreshRowOfOnlyItsFields() {
        assertEquals(new RecordDelta.Upsert(KEY, B9),
                ThrottlingListener.coalesce(DELETE, new RecordDelta.Patch(KEY, B9)));
    }

    @Test
    void aPatchOverAPendingClearStandsAlone() {
        final RecordDelta patch = new RecordDelta.Patch(KEY, B9);
        assertSame(patch, ThrottlingListener.coalesce(CLEAR, patch));
    }
}
