/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Atomic reseed (#45): a table's contents are replaced in one committed batch — no intermediate is visible. */
class MaterializedTableReseedTest {

    private final MaterializedTable table = new MaterializedTable("t");
    private final List<RecordDelta> received = new ArrayList<>();

    private static RecordDelta up(final String key, final long n) {
        return new RecordDelta.Upsert(RecordKey.of(key), FieldMap.builder().int64("n", n).build());
    }

    /** "+k=n" for an Upsert, "-k" for a Delete — a compact, order-independent summary of a delivered delta. */
    private static String summarize(final RecordDelta delta) {
        return switch (delta) {
            case RecordDelta.Upsert upsert -> "+" + upsert.key().value() + "=" + upsert.fields().getLong("n");
            case RecordDelta.Delete delete -> "-" + delete.key().value();
            default -> "?";
        };
    }

    private List<String> delivered() {
        return received.stream().map(MaterializedTableReseedTest::summarize).sorted().toList();
    }

    @Test
    void buffersDuringReseedAndDeliversNothingUntilCommit() {
        table.apply(up("a", 1));
        table.apply(up("b", 2));
        table.tap(received::add); // snapshot: +a, +b
        received.clear();

        final MaterializedTable.ReseedSession session = table.beginReseed();
        table.apply(up("a", 10)); // buffered into the shadow
        table.apply(up("c", 30)); // buffered
        assertEquals(0, received.size(), "nothing is delivered while the reseed buffers");
        assertEquals(2, table.size(), "the live rows are unchanged until commit");

        session.commit();
        assertEquals(2, table.size(), "committed to the new row set {a, c}");
        // diff old{a=1,b=2} → new{a=10,c=30}: delete b, upsert a=10, upsert c=30.
        assertEquals(List.of("+a=10", "+c=30", "-b"), delivered());
    }

    /**
     * Every delta kind mutates the shadow as it would the live rows: a patch merges onto a buffered row
     * and becomes the row of a key with none, a delete removes a buffered row, and a clear empties the
     * shadow, so only what is buffered after it survives. Mutations: a patch that replaces rather than
     * merges → {@code a} loses {@code m}; a delete or clear that is ignored → {@code b} or {@code x} survives.
     */
    @Test
    void everyDeltaKindMutatesTheShadowAsItWouldTheRows() {
        table.apply(up("old", 1));
        final MaterializedTable.ReseedSession session = table.beginReseed();
        table.apply(up("x", 9));
        table.apply(new RecordDelta.Clear());                     // empties the shadow: x and old go
        table.apply(new RecordDelta.Upsert(RecordKey.of("a"), FieldMap.builder().int64("n", 1).int64("m", 2).build()));
        table.apply(new RecordDelta.Patch(RecordKey.of("a"), FieldMap.builder().int64("n", 5).build()));
        table.apply(new RecordDelta.Patch(RecordKey.of("p"), FieldMap.builder().int64("n", 7).build()));
        table.apply(up("b", 3));
        table.apply(new RecordDelta.Delete(RecordKey.of("b")));
        table.tap(received::add);
        received.clear();

        session.commit();

        assertEquals(List.of("+a=5", "+p=7", "-old"), delivered());
        final List<FieldMap> rows = new ArrayList<>();
        table.tap(delta -> rows.add(((RecordDelta.Upsert) delta).fields()));
        assertTrue(rows.contains(FieldMap.builder().int64("n", 5).int64("m", 2).build()),
                "the patch merged onto the buffered row: " + rows);
        assertEquals(2, rows.size(), "the shadow held exactly a and p");
    }

    @Test
    void commitDeliversTheMinimalDiffSkippingUnchangedRows() {
        table.apply(up("a", 1));
        table.apply(up("b", 2));
        table.apply(up("c", 4));
        table.tap(received::add);
        received.clear();

        final MaterializedTable.ReseedSession session = table.beginReseed();
        table.apply(up("a", 1)); // unchanged (equal FieldMap) — must be skipped
        table.apply(up("b", 3)); // changed
        table.apply(up("d", 5)); // added
        session.commit();

        assertEquals(List.of("+b=3", "+d=5", "-c"), delivered(),
                "unchanged 'a' is skipped; 'b' changed → upsert; 'd' added → upsert; 'c' removed → delete");
    }

    @Test
    void aTapCreatedDuringReseedGetsTheOldSnapshotThenTheCommitDiff() {
        table.apply(up("a", 1));
        table.apply(up("b", 2));

        final MaterializedTable.ReseedSession session = table.beginReseed();
        table.apply(up("a", 10)); // buffered
        table.apply(up("c", 30)); // buffered
        table.tap(received::add); // attaches mid-reseed → snapshots the OLD rows, not the shadow
        assertEquals(List.of("+a=1", "+b=2"), delivered(),
                "a tap attaching mid-reseed sees the OLD contents, never the buffered shadow");
        received.clear();

        session.commit();
        assertEquals(List.of("+a=10", "+c=30", "-b"), delivered(), "then it converges via the commit diff");
    }

    @Test
    void collapsesIntermediateUpdatesToTheSameKeyDuringReseed() {
        // Models a join reseeding a left row unenriched, then enriched: only the final value must be delivered.
        table.tap(received::add); // empty snapshot

        final MaterializedTable.ReseedSession session = table.beginReseed();
        table.apply(up("a", 1)); // the intermediate (unenriched) — buffered
        table.apply(up("a", 2)); // the final (enriched) — overwrites in the shadow
        session.commit();

        assertEquals(List.of("+a=2"), delivered(), "only the final value is delivered, not the intermediate");
    }

    @Test
    void abortPreservesTheOldRowsAndDeliversNothing() {
        table.apply(up("a", 1));
        table.tap(received::add);
        received.clear();

        final MaterializedTable.ReseedSession session = table.beginReseed();
        table.apply(up("a", 99)); // buffered
        table.apply(up("b", 2)); // buffered
        session.close(); // abort — the session was never committed

        assertEquals(0, received.size(), "an aborted reseed delivers nothing");
        assertEquals(1, table.size(), "the old rows survive an abort");

        table.apply(up("c", 3)); // the table works normally again after an abort
        assertTrue(delivered().contains("+c=3"), "applies resume delivering after an abort");
    }

    /** Records begin/end bracket + delta events so a test can assert a reseed is delivered as one batch. */
    private static final class BatchingSink implements ViewDeltaSink {
        private final List<String> events = new ArrayList<>();
        private boolean throwOnDelta;

        @Override
        public void onViewDelta(final ViewDelta delta) {
            events.add("delta");
            if (throwOnDelta) {
                throw new IllegalStateException("view sink boom");
            }
        }

        @Override
        public void beginBatch() {
            events.add("begin");
        }

        @Override
        public void endBatch() {
            events.add("end");
        }
    }

    @Test
    void aReseedIsBracketedByBeginBatchAndEndBatchOnEachViewSink() {
        table.apply(up("a", 1));
        table.apply(up("b", 2));
        final BatchingSink sink = new BatchingSink();
        table.createView(RowFilter.all(), List.of(SortKey.asc("n")), Viewport.of(0, 100), sink);
        sink.events.clear(); // drop the initial seed emission

        try (MaterializedTable.ReseedSession session = table.beginReseed()) {
            table.apply(up("a", 10));
            table.apply(up("c", 30));
            session.commit();
        }

        // The sink saw beginBatch, then the reseed diff deltas, then endBatch — so a batching sink (production
        // SubSink) can hand the whole reseed to the scheduler atomically.
        assertEquals("begin", sink.events.get(0), "the reseed opens a batch on the view sink");
        assertEquals("end", sink.events.get(sink.events.size() - 1), "and closes it after the diff");
        assertTrue(sink.events.contains("delta"), "the reseed delivered at least one view delta");
        assertTrue(sink.events.subList(1, sink.events.size() - 1).stream().allMatch("delta"::equals),
                "every reseed delta is delivered strictly between beginBatch and endBatch");
    }

    @Test
    void endBatchRunsEvenIfAViewSinkThrowsDuringTheReseed() {
        table.apply(up("a", 1));
        final BatchingSink sink = new BatchingSink();
        table.createView(RowFilter.all(), List.of(SortKey.asc("n")), Viewport.of(0, 100), sink);
        sink.events.clear();
        sink.throwOnDelta = true;

        try (MaterializedTable.ReseedSession session = table.beginReseed()) {
            table.apply(up("b", 2));
            assertThrows(RuntimeException.class, session::commit); // the sink throws during view delivery
        }

        // Despite the throw, endBatch ran (commitReseed brackets each view in try/finally) — so the sink is
        // never left in a half-open batch that would trap later live deltas.
        assertTrue(sink.events.contains("end"), "endBatch runs even when a view sink throws mid-reseed");
    }

    private static RecordDelta node(final String id, final String parent) {
        return new RecordDelta.Upsert(RecordKey.of(id),
                FieldMap.builder().string("id", id).string("parent", parent).build());
    }

    @Test
    void aReseedBracketsATreeViewSinkToo() {
        // A tree view re-flattens on every row change, so bracketing its reseed is what makes it atomic.
        final MaterializedTable tree = new MaterializedTable("tree");
        tree.apply(node("a", ""));
        tree.apply(node("b", ""));
        final BatchingSink sink = new BatchingSink();
        tree.createTreeView("parent", List.of(SortKey.asc("id")), Set.of(), Viewport.of(0, 100), sink);
        sink.events.clear();

        try (MaterializedTable.ReseedSession session = tree.beginReseed()) {
            tree.apply(node("a", "")); // unchanged
            tree.apply(node("c", "")); // added
            session.commit();
        }

        assertEquals("begin", sink.events.get(0), "the reseed brackets the tree view sink");
        assertEquals("end", sink.events.get(sink.events.size() - 1));
    }

    @Test
    void beginReseedRejectsANestedReseed() {
        table.beginReseed();
        assertThrows(IllegalStateException.class, table::beginReseed);
    }

    @Test
    void aCommittedSessionCloseIsANoOp() {
        table.apply(up("a", 1));
        table.tap(received::add);
        received.clear();

        try (MaterializedTable.ReseedSession session = table.beginReseed()) {
            table.apply(up("a", 1)); // reseed REPLACES, so re-emit the surviving row
            table.apply(up("b", 2));
            session.commit(); // commit inside try-with-resources; close() must not re-abort
        }
        assertEquals(2, table.size(), "the committed reseed stands after close()");
        assertTrue(delivered().contains("+b=2"));
    }
}
