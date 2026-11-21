/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** The atomic snapshot+subscribe delta tap (#45): a consistent snapshot then an ordered live stream. */
class MaterializedTableTapTest {

    private final MaterializedTable table = new MaterializedTable("t");
    private final List<RecordDelta> received = new ArrayList<>();

    private static RecordDelta upsert(final String key, final long n) {
        return new RecordDelta.Upsert(RecordKey.of(key), FieldMap.builder().int64("n", n).build());
    }

    @Test
    void replaysASnapshotThenDeliversLiveDeltasInOrder() throws Exception {
        table.apply(upsert("a", 1));
        table.apply(upsert("b", 2));

        final AutoCloseable tap = table.tap(received::add);
        // The snapshot: an Upsert per current row (exactly the two rows present at tap time).
        assertEquals(2, received.size(), "the current rows are replayed as Upserts");
        assertEquals(List.of("a", "b"),
                received.stream().map(d -> ((RecordDelta.Upsert) d).key().value()).sorted().toList());

        // Live deltas follow, in application order.
        table.apply(upsert("c", 3));
        table.apply(new RecordDelta.Delete(RecordKey.of("a")));
        assertEquals(4, received.size());
        assertEquals("c", ((RecordDelta.Upsert) received.get(2)).key().value());
        assertInstanceOf(RecordDelta.Delete.class, received.get(3));

        tap.close();
    }

    @Test
    void closingATapStopsDelivery() throws Exception {
        final AutoCloseable tap = table.tap(received::add);
        table.apply(upsert("a", 1));
        assertEquals(1, received.size());

        tap.close();
        table.apply(upsert("b", 2));
        assertEquals(1, received.size(), "no delivery after close");
    }

    @Test
    void deliversPatchAndClearFaithfully() {
        table.apply(upsert("a", 1));
        table.tap(received::add);
        received.clear();

        table.apply(new RecordDelta.Patch(RecordKey.of("a"), FieldMap.builder().int64("n", 9).build()));
        table.apply(new RecordDelta.Clear());
        assertEquals(2, received.size());
        assertInstanceOf(RecordDelta.Patch.class, received.get(0));
        assertInstanceOf(RecordDelta.Clear.class, received.get(1));
    }

    @Test
    void aTapListenerMayDriveAnotherTable() {
        // The virtual-table case: delivery is OFF this table's monitor, so the listener can freely acquire
        // another table's monitor (no cross-table lock chain from ingest).
        final MaterializedTable downstream = new MaterializedTable("d");
        table.tap(delta -> {
            if (delta instanceof final RecordDelta.Upsert u) {
                downstream.apply(u);
            }
        });
        table.apply(upsert("a", 1));
        table.apply(upsert("b", 2));
        assertEquals(2, downstream.size(), "the listener fed the downstream table from off-monitor delivery");
    }

    @Test
    void everyTapReceivesTheStreamAndSnapshot() {
        table.apply(upsert("a", 1));
        final List<RecordDelta> second = new ArrayList<>();
        table.tap(received::add);
        table.tap(second::add); // taps at a different time still each get their own snapshot
        assertEquals(1, received.size(), "the first tap's snapshot");
        assertEquals(1, second.size(), "the second tap's snapshot");

        table.apply(upsert("b", 2));
        assertEquals(2, received.size());
        assertEquals(2, second.size());
    }

    @Test
    @Timeout(5)
    void aReentrantSameTableApplyIsQueuedNotNestedAndNeverDeadlocks() {
        // Two taps whose listeners re-enter apply() on the SAME table. With a per-tap delivery lock this
        // would deadlock across the two taps; the single-drainer flag makes a re-entrant apply merely
        // enqueue for the active drainer (delivered after the current callback, never nested), so it can't
        // deadlock. The @Timeout catches a regression as a failure rather than a hung suite.
        final List<String> tap1 = new ArrayList<>();
        final List<String> tap2 = new ArrayList<>();
        final boolean[] reentered = {false};
        table.tap(delta -> {
            if (delta instanceof final RecordDelta.Upsert u) {
                tap1.add(u.key().value());
                if (!reentered[0]) {
                    reentered[0] = true;
                    table.apply(upsert("reentrant", 7)); // re-enter once (bounded)
                }
            }
        });
        table.tap(delta -> {
            if (delta instanceof final RecordDelta.Upsert u) {
                tap2.add(u.key().value());
            }
        });

        table.apply(upsert("a", 1));

        assertEquals(List.of("a", "reentrant"), tap1, "delivered in order, the re-entrant row after 'a'");
        assertEquals(List.of("a", "reentrant"), tap2, "the other tap also gets the re-entrant row, in order");
    }

    @Test
    void closingMidStreamStopsFurtherDelivery() {
        final AutoCloseable[] handle = new AutoCloseable[1];
        handle[0] = table.tap(delta -> {
            received.add(delta);
            if (received.size() == 2) {
                closeQuietly(handle[0]); // close from within the listener, mid-stream
            }
        });
        table.apply(upsert("a", 1));
        table.apply(upsert("b", 2)); // the listener closes on this one
        table.apply(upsert("c", 3)); // must not be delivered — the tap is detached

        assertEquals(2, received.size(), "no delivery after an in-listener close");
        assertFalse(received.stream().anyMatch(d -> d instanceof RecordDelta.Upsert u
                && "c".equals(u.key().value())));
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aListenerExceptionIsIsolatedAndTheTapKeepsDraining() {
        // A listener that throws on one delta must not wedge the tap (leave the drainer role stuck) nor break
        // ingest: the bad delta is dropped, and the stream continues.
        table.tap(delta -> {
            if (delta instanceof final RecordDelta.Upsert u) {
                if ("boom".equals(u.key().value())) {
                    throw new IllegalStateException("boom");
                }
                received.add(delta);
            }
        });
        table.apply(upsert("a", 1));    // delivered
        table.apply(upsert("boom", 2)); // the listener throws — dropped, ingest keeps going
        table.apply(upsert("c", 3));    // still delivered: the tap was not wedged

        assertEquals(List.of("a", "c"),
                received.stream().map(d -> ((RecordDelta.Upsert) d).key().value()).toList());
    }

    @Test
    void deliversAConcurrentLiveStreamInOrderExactlyOnce() throws InterruptedException {
        // A writer thread applies while the main thread taps + a listener that briefly blocks on its first
        // delivery — exercising the queue/drain path across threads. Every delta must arrive once, in order.
        for (int i = 0; i < 50; i++) {
            table.apply(upsert("k" + i, i)); // pre-existing rows → part of the snapshot
        }
        final List<Long> seen = new ArrayList<>();
        final Thread writer = new Thread(() -> {
            for (int i = 50; i < 100; i++) {
                table.apply(upsert("k" + i, i));
            }
        });
        table.tap(delta -> {
            if (delta instanceof final RecordDelta.Upsert u) {
                seen.add(u.fields().getLong("n"));
            }
        });
        writer.start();
        writer.join();

        // Exactly 100 rows delivered (50 snapshot + 50 live), each n once, and the live half is in order.
        assertEquals(100, seen.size());
        assertEquals(100, seen.stream().distinct().count(), "each row delivered exactly once");
        final List<Long> live = seen.stream().filter(n -> n >= 50).toList();
        assertEquals(live.stream().sorted().toList(), live, "the live deltas arrive in application order");
    }
}
