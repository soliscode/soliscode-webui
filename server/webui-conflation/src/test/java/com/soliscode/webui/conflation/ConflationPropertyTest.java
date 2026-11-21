/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.util.Iterator;
import java.util.List;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.ViewDeltaSink;
import com.soliscode.webui.view.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The M1.6 acceptance property (ADR-0014, D2): for any delta sequence and flush schedule, the
 * conflated stream applied client-side converges to exactly the engine's final viewport state — no
 * key's latest value is ever lost — while emitting no more deltas than the un-conflated view.
 */
class ConflationPropertyTest {

    @Property(tries = 300)
    void conflatedStreamConvergesToTheEngineView(
            @ForAll("ops") final List<Op> ops,
            @ForAll("filters") final int filterChoice,
            @ForAll("sorts") final List<SortKey> sort,
            @ForAll("viewports") final Viewport viewport) {
        final MaterializedTable table = new MaterializedTable("t");
        final RowFilter filter = filterFor(filterChoice);

        // The un-conflated view is the oracle.
        final WindowModel direct = new WindowModel();
        final int[] directCount = {0};
        final ViewDeltaSink directSink = delta -> {
            directCount[0]++;
            direct.onViewDelta(delta);
        };
        table.createView(filter, sort, viewport, directSink);

        // The conflated view: identical config, fed through the scheduler.
        final WindowModel conflated = new WindowModel();
        final int[] conflatedCount = {0};
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            conflatedCount[0] += batch.size();
            batch.forEach(conflated::onViewDelta);
        });
        final ViewDeltaSink subSink = scheduler.register(7);
        table.createView(filter, sort, viewport, subSink);

        int n = 0;
        for (final Op op : ops) {
            applyOp(table, op);
            if (++n % 4 == 0) {
                scheduler.flush(7);
            }
        }
        scheduler.flush(7);

        assertEquals(direct.keys(), conflated.keys(), "window order");
        assertEquals(direct.total(), conflated.total(), "total rows");
        for (final RecordKey key : direct.keys()) {
            assertEquals(direct.fieldsOf(key), conflated.fieldsOf(key), "fields for " + key);
        }
        assertTrue(conflatedCount[0] <= directCount[0],
                "conflation must not amplify the delta count (" + conflatedCount[0] + " > "
                        + directCount[0] + ")");
    }

    /**
     * #245: the same convergence with deltas arriving WHILE a batch is being delivered, and deliveries
     * failing at random. The scheduler no longer holds a subscription's state across delivery, so a
     * change can land between "batch computed" and "batch settled"; settling the client mirror to what
     * is CURRENT at that point (rather than what was sent) would mark those changes delivered when they
     * were not, and the conflated window would diverge from the oracle. The ops run on the delivering
     * thread, from inside {@code onFlush}, so the interleaving is exact rather than timing-dependent.
     */
    @Property(tries = 300)
    void convergesWhenDeltasArriveDuringDeliveryAndDeliveriesFail(
            @ForAll("ops") final List<Op> ops,
            @ForAll("filters") final int filterChoice,
            @ForAll("sorts") final List<SortKey> sort,
            @ForAll("viewports") final Viewport viewport,
            @ForAll("deliveries") final List<Delivery> deliveries) {
        final MaterializedTable table = new MaterializedTable("t");
        final RowFilter filter = filterFor(filterChoice);
        final WindowModel direct = new WindowModel();
        table.createView(filter, sort, viewport, direct);

        final WindowModel conflated = new WindowModel();
        final Iterator<Op> pending = ops.iterator();
        final Iterator<Delivery> plan = deliveries.iterator();
        final boolean[] settling = {false};
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            final Delivery d = settling[0] || !plan.hasNext() ? new Delivery(0, false) : plan.next();
            // Ops land mid-delivery: after the batch was computed, before it settles.
            for (int i = 0; i < d.opsDuring() && pending.hasNext(); i++) {
                applyOp(table, pending.next());
            }
            if (d.fails()) {
                throw new IllegalStateException("induced delivery failure");
            }
            batch.forEach(conflated::onViewDelta);
        });
        table.createView(filter, sort, viewport, scheduler.register(7));

        int n = 0;
        while (pending.hasNext()) {
            applyOp(table, pending.next());
            if (++n % 3 == 0) {
                scheduler.flush(7);
            }
        }
        // Settle: no more failures, no more mid-delivery ops; flush until nothing is left to send.
        settling[0] = true;
        scheduler.flush(7);
        scheduler.flush(7);

        assertEquals(direct.keys(), conflated.keys(), "window order");
        assertEquals(direct.total(), conflated.total(), "total rows");
        for (final RecordKey key : direct.keys()) {
            assertEquals(direct.fieldsOf(key), conflated.fieldsOf(key), "fields for " + key);
        }
    }

    @Provide
    Arbitrary<List<Delivery>> deliveries() {
        return Combinators.combine(Arbitraries.integers().between(0, 3), Arbitraries.of(false, false, true))
                .as(Delivery::new).list().ofMaxSize(40);
    }

    /** One delivery's behaviour: how many ops land while it is in flight, and whether it fails. */
    record Delivery(int opsDuring, boolean fails) { }

    private static void applyOp(final MaterializedTable table, final Op op) {
        switch (op.kind()) {
            case 0, 3 -> table.apply(new RecordDelta.Upsert(op.key(), op.fields()));
            case 1 -> table.apply(new RecordDelta.Patch(op.key(), op.fields()));
            default -> table.apply(new RecordDelta.Delete(op.key()));
        }
    }

    private static RowFilter filterFor(final int choice) {
        return switch (choice) {
            case 1 -> (key, r) -> {
                final Long a = r.getLong("a");
                return a != null && a >= 3;
            };
            case 2 -> (key, r) -> {
                final String b = r.getString("b");
                return "x".equals(b) || "y".equals(b);
            };
            default -> RowFilter.all();
        };
    }

    @Provide
    Arbitrary<List<Op>> ops() {
        final Arbitrary<RecordKey> key = Arbitraries.integers().between(0, 11)
                .map(i -> RecordKey.of("k" + i));
        final Arbitrary<Long> a = Arbitraries.longs().between(0, 6);
        final Arbitrary<String> b = Arbitraries.of("x", "y", "z", "w");
        final Arbitrary<Double> c = Arbitraries.doubles().between(0.0, 4.0).ofScale(1);
        final Arbitrary<Integer> kind = Arbitraries.integers().between(0, 3);
        final Arbitrary<Op> op = Combinators.combine(kind, key, a, b, c).as((kd, ky, av, bv, cv) -> {
            if (kd == 2) {
                return new Op(2, ky, FieldMap.empty());
            }
            if (kd == 1 || kd == 3) {
                return new Op(kd, ky, FieldMap.builder().int64("a", av).float64("c", cv).build());
            }
            return new Op(0, ky,
                    FieldMap.builder().int64("a", av).string("b", bv).float64("c", cv).build());
        });
        return op.list().ofMaxSize(80);
    }

    @Provide
    Arbitrary<Integer> filters() {
        return Arbitraries.integers().between(0, 2);
    }

    @Provide
    Arbitrary<List<SortKey>> sorts() {
        final Arbitrary<SortKey> sortKey = Combinators.combine(
                Arbitraries.of("a", "b", "c"),
                Arbitraries.of(SortKey.Direction.ASC, SortKey.Direction.DESC)).as(SortKey::new);
        return sortKey.list().ofMinSize(1).ofMaxSize(2);
    }

    @Provide
    Arbitrary<Viewport> viewports() {
        return Combinators.combine(
                Arbitraries.integers().between(0, 12),
                Arbitraries.integers().between(0, 8)).as(Viewport::new);
    }

    /** A generated table operation: 0 = upsert, 1 = patch, 2 = delete, 3 = shrinking upsert. */
    private record Op(int kind, RecordKey key, FieldMap fields) {
    }
}
