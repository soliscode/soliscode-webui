/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every frame a client can be flushed is a state the view actually held between two operations (#306).
 * The production sink delivers a {@code beginBatch}/{@code endBatch} bracket as one conflated batch, and
 * the conflation timer may flush between any two deltas outside one. So outside a bracket, every delta is
 * a point a client can observe; inside one, only its close is. This sink records the client's window at
 * each such point, and each operation must show only its before or after state, never one in between.
 */
class ViewFrameAtomicityTest {

    private MaterializedTable table;
    private FlushableClient client;

    private static RecordKey k(final String id) {
        return RecordKey.of(id);
    }

    private static FieldMap level(final String symbol, final long price) {
        return FieldMap.builder().string("symbol", symbol).int64("price", price).build();
    }

    private static FieldMap node(final String name, final String parent) {
        return FieldMap.builder().string("name", name).string("parent", parent).build();
    }

    private void upsert(final String key, final FieldMap fields) {
        table.apply(new RecordDelta.Upsert(k(key), fields));
    }

    private static RowFilter symbol(final String s) {
        return (key, row) -> s.equals(row.getString("symbol"));
    }

    /** Two books: A at prices 100..109, B at 50..59, so A fills a price-desc window unlinked. */
    private void seedBooks() {
        for (int p = 0; p < 10; p++) {
            upsert("A|" + (100 + p), level("A", 100 + p));
            upsert("B|" + (50 + p), level("B", 50 + p));
        }
    }

    @BeforeEach
    void setUp() {
        table = new MaterializedTable("t");
        client = new FlushableClient();
    }

    @Test
    void aFilterChangeIsOneFrame() {
        seedBooks();
        final ViewInstance view = table.createView(RowFilter.all(), List.of(SortKey.desc("price")),
                Viewport.of(0, 12), client);
        client.op("unlinked → B", () -> view.updateFilter(symbol("B")));
        client.op("B → A", () -> view.updateFilter(symbol("A")));
        client.op("A → all", () -> view.updateFilter(RowFilter.all()));
    }

    @Test
    void aSortOrFullStateUpdateIsOneFrame() {
        seedBooks();
        final ViewInstance view = table.createView(RowFilter.all(), List.of(SortKey.desc("price")),
                Viewport.of(0, 12), client);
        client.op("reverse sort", () -> view.updateSort(List.of(SortKey.asc("price"))));
        client.op("sort and filter", () -> view.applyUpdate(List.of(SortKey.desc("price")), symbol("B"), Set.of()));
    }

    @Test
    void aScrollIsOneFrame() {
        seedBooks();
        final ViewInstance view = table.createView(RowFilter.all(), List.of(SortKey.desc("price")),
                Viewport.of(0, 6), client);
        client.op("scroll 4", () -> view.setViewport(Viewport.of(4, 6)));
        client.op("jump", () -> view.setViewport(Viewport.of(14, 6)));
    }

    @Test
    void anIngestThatShiftsTheWindowIsOneFrame() {
        seedBooks();
        table.createView(RowFilter.all(), List.of(SortKey.desc("price")), Viewport.of(0, 6), client);
        client.op("insert at the top", () -> upsert("A|200", level("A", 200)));
        client.op("move to the bottom", () -> upsert("A|200", level("A", 1)));
        client.op("delete from the top", () -> table.apply(new RecordDelta.Delete(k("A|109"))));
        client.op("clear", () -> table.apply(new RecordDelta.Clear()));
    }

    @Test
    void aTreeChangeIsOneFrame() {
        upsert("r1", node("root-a", ""));
        upsert("r2", node("root-b", ""));
        upsert("c1", node("child-1", "r1"));
        upsert("c2", node("child-2", "r1"));
        upsert("g1", node("grand-1", "c1"));
        final TreeViewInstance view = table.createTreeView("parent", List.of(SortKey.asc("name")),
                Set.of(), Viewport.of(0, 50), client);
        client.op("expand", () -> view.updateExpanded(Set.of(k("r1"), k("c1"))));
        client.op("sort", () -> view.updateSort(List.of(SortKey.desc("name"))));
        client.op("scroll", () -> view.setViewport(Viewport.of(1, 2)));
        client.op("ingest", () -> upsert("c0", node("child-0", "r1")));
    }

    /** Creating a view seeds it: the seed is one frame too. */
    @Test
    void aSeedIsOneFrame() {
        seedBooks();
        client.op("create a flat view", () -> table.createView(RowFilter.all(), List.of(SortKey.desc("price")),
                Viewport.of(0, 12), client));
        assertEquals(1, client.lastOpPoints, "the seed reaches the client once");
    }

    /**
     * The hot path is unchanged: a change below the viewport emits at most TotalRows, one delta, with no
     * bracket (a bracket would cost two extra sink calls per record on the dominant ingest path).
     */
    @Test
    void aChangeBelowTheViewportIsOneDeltaWithoutABracket() {
        seedBooks();
        final int[] calls = new int[3]; // deltas, begins, ends
        final ViewDeltaSink counting = new ViewDeltaSink() {
            @Override
            public void onViewDelta(final ViewDelta delta) {
                calls[0]++;
            }

            @Override
            public void beginBatch() {
                calls[1]++;
            }

            @Override
            public void endBatch() {
                calls[2]++;
            }
        };
        table.createView(RowFilter.all(), List.of(SortKey.desc("price")), Viewport.of(0, 4), counting);
        calls[0] = 0;
        calls[1] = 0;
        calls[2] = 0;
        upsert("B|1", level("B", 1)); // a new lowest price: below the 4-row window, total 20 → 21
        assertEquals(1, calls[0], "one delta, TotalRows");
        assertEquals(0, calls[1] + calls[2], "no bracket on the below-window path");
        upsert("B|1", level("B", 2)); // moves, still below the window, total unchanged
        assertEquals(1, calls[0], "nothing visible changed, nothing emitted");
        assertEquals(0, calls[1] + calls[2], "still no bracket");
    }

    /** A reseed nests every view's per-row brackets inside its own: still exactly one frame. */
    @Test
    void aReseedIsStillOneFrame() {
        seedBooks();
        table.createView(RowFilter.all(), List.of(SortKey.desc("price")), Viewport.of(0, 12), client);
        client.op("reseed", () -> {
            final MaterializedTable.ReseedSession session = table.beginReseed();
            for (int p = 0; p < 10; p++) {
                upsert("C|" + (300 + p), level("C", 300 + p));
            }
            session.commit();
        });
        assertEquals(1, client.lastOpPoints, "the reseed's nested brackets close once");
    }

    /**
     * The client: applies every delta, and records its window wherever a flush could fall. Unbalanced
     * brackets fail the test.
     */
    private static final class FlushableClient implements ViewDeltaSink {

        private final WindowModel model = new WindowModel();
        private final List<Frame> observed = new ArrayList<>();
        private int depth;
        private int lastOpPoints;

        @Override
        public void onViewDelta(final ViewDelta delta) {
            model.onViewDelta(delta);
            if (depth == 0) {
                observed.add(frame());
            }
        }

        @Override
        public void beginBatch() {
            // The sink contract: never nested (SubSink keeps one flag, so a nested close would end the
            // outer batch early). The view counts nesting and passes on only the outermost pair.
            assertEquals(0, depth, "beginBatch nested inside an open batch");
            depth++;
        }

        @Override
        public void endBatch() {
            assertTrue(depth > 0, "endBatch without beginBatch");
            if (--depth == 0) {
                observed.add(frame());
            }
        }

        void op(final String name, final Runnable operation) {
            final Frame before = frame();
            observed.clear();
            operation.run();
            assertEquals(0, depth, name + ": every bracket closed");
            final Frame after = frame();
            lastOpPoints = observed.size();
            for (int i = 0; i < observed.size(); i++) {
                final Frame seen = observed.get(i);
                assertTrue(seen.equals(before) || seen.equals(after), name + ": flush point " + (i + 1) + " of "
                        + observed.size() + " shows a frame the view never held: " + seen + "\nbefore: " + before
                        + "\nafter:  " + after);
            }
        }

        private Frame frame() {
            final Map<RecordKey, FieldMap> rows = new HashMap<>();
            for (final RecordKey key : model.keys()) {
                rows.put(key, model.fieldsOf(key));
            }
            return new Frame(model.total(), model.keys(), rows);
        }
    }

    private record Frame(long total, List<RecordKey> order, Map<RecordKey, FieldMap> rows) {
    }
}
