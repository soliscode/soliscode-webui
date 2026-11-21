/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The diff a pull source does NOT have to write (ADR-0035 §4).
 *
 * <p>Each case below is a way the naive version is wrong. That is the whole argument for putting this
 * in the framework: a source that polls internally re-implements all of it, and gets it subtly
 * different — and "subtly different" here means inventing deletions, which is data disappearing from
 * a panel for no reason a user could act on.
 */
final class SnapshotDiffTest {

    private static Map<RecordKey, FieldMap> rows(final Object... keysAndDirs) {
        final Map<RecordKey, FieldMap> out = new LinkedHashMap<>();
        for (int i = 0; i < keysAndDirs.length; i += 2) {
            out.put(RecordKey.of((String) keysAndDirs[i]),
                    FieldMap.builder().put("name", keysAndDirs[i + 1]).build());
        }
        return out;
    }

    /** A row the framework does not hold is an insert. */
    @Test
    void anUnheldRowIsAnUpsert() {
        final SnapshotDiff.Delta delta = SnapshotDiff.between(Map.of(), rows("k1", "a"), false);

        assertEquals(1, delta.upserts().size());
        assertTrue(delta.deletes().isEmpty());
    }

    /** A row whose fields are unchanged produces nothing — a refresh is not a re-send. */
    @Test
    void anUnchangedRowProducesNothing() {
        final Map<RecordKey, FieldMap> held = rows("k1", "a");

        assertTrue(SnapshotDiff.between(held, rows("k1", "a"), false).isEmpty(),
                "re-materialising an unchanged scope must be silent, or every cadence tick is a storm");
    }

    /**
     * A changed row is emitted WHOLE, never as a patch.
     *
     * <p>A pull source returns a complete row, so a field that disappeared between snapshots must
     * disappear from the held row — and a patch cannot express a removal. The whole row is both
     * simpler and the only correct answer.
     */
    @Test
    void aChangedRowIsEmittedWhole() {
        final Map<RecordKey, FieldMap> held = new LinkedHashMap<>();
        held.put(RecordKey.of("k1"), FieldMap.builder().put("name", "a").put("gone", "x").build());

        final SnapshotDiff.Delta delta = SnapshotDiff.between(held, rows("k1", "a"), false);

        assertEquals(1, delta.upserts().size());
        final FieldMap emitted = delta.upserts().get(RecordKey.of("k1"));
        assertEquals(1, emitted.size(), "the row is replaced, so the vanished field is gone from it");
    }

    /** A row the snapshot did not return is a delete — the ordinary case a pull source exists for. */
    @Test
    void aRowMissingFromTheSnapshotIsDeleted() {
        final SnapshotDiff.Delta delta =
                SnapshotDiff.between(rows("k1", "a", "k2", "b"), rows("k1", "a"), false);

        assertEquals(java.util.Set.of(RecordKey.of("k2")), delta.deletes());
        assertTrue(delta.upserts().isEmpty(), "the surviving row did not change");
    }

    /**
     * A TRUNCATED snapshot never generates deletes.
     *
     * <p>It was cut at `maxRows` and says nothing whatever about the rows beyond the cut. Reading
     * their absence as deletion would delete most of a large scope on every refresh — and re-insert
     * it on the next one, forever. This is the rule that separates a working pull source from one
     * that flickers.
     */
    @Test
    void aTruncatedSnapshotNeverDeletes() {
        final SnapshotDiff.Delta delta =
                SnapshotDiff.between(rows("k1", "a", "k2", "b"), rows("k1", "a"), true);

        assertTrue(delta.deletes().isEmpty(), "the rows beyond the cut were not reported gone");
        assertTrue(delta.upserts().isEmpty());
    }

    /** ...while a truncated snapshot still UPDATES and INSERTS what it did return. */
    @Test
    void aTruncatedSnapshotStillUpsertsWhatItReturned() {
        final SnapshotDiff.Delta delta =
                SnapshotDiff.between(rows("k1", "a"), rows("k1", "changed", "k2", "new"), true);

        assertEquals(2, delta.upserts().size(), "a cut result is still authoritative for what it holds");
        assertTrue(delta.deletes().isEmpty());
    }

    /**
     * An EMPTY untruncated snapshot deletes everything held — and that is correct.
     *
     * <p>A source that returns nothing for a scope is saying the scope is empty: a process exited, a
     * directory was emptied. Suppressing that would leave rows on screen with nothing to remove them.
     * It is worth pinning precisely because it looks like the failure case the truncation rule guards
     * against, and is its opposite.
     */
    @Test
    void anEmptyUntruncatedSnapshotDeletesWhatWasHeld() {
        final SnapshotDiff.Delta delta = SnapshotDiff.between(rows("k1", "a"), Map.of(), false);

        assertEquals(java.util.Set.of(RecordKey.of("k1")), delta.deletes());
    }
}
