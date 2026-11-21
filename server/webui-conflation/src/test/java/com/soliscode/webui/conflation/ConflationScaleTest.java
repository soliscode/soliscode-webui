/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.ViewDeltaSink;
import com.soliscode.webui.view.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ConflationPropertyTest} at the scale the demo actually runs (#166): a table an order of
 * magnitude LARGER than its window, re-ranking many rows per tick. That test generates 12 keys into
 * a viewport of up to 8, so a row crossing the window boundary is incidental; here it is the
 * dominant event, and it is what makes Enter/Leave churn — rather than Patch — the main traffic.
 *
 * <p>The un-conflated view is the oracle, as it is there. {@code ViewInstanceScaleTest} separately
 * pins that view against a from-scratch recompute at the same scale, so the two together say the
 * conflated client sees true rank order and not merely the same answer as an equally wrong engine.
 */
class ConflationScaleTest {

    private static final int KEYS = 500;
    private static final int WINDOW = 50;

    @Test
    void conflationPreservesRankOrderWhenTheWindowIsFarSmallerThanTheTable() {
        final List<SortKey> sort = List.of(SortKey.desc("cpu"));
        final MaterializedTable table = new MaterializedTable("processes");
        final Random random = new Random(20260902L);

        final WindowModel direct = new WindowModel();
        final WindowModel conflated = new WindowModel();
        final ConflationScheduler scheduler =
                new ConflationScheduler((subId, batch) -> batch.forEach(conflated::onViewDelta));
        final ViewDeltaSink subSink = scheduler.register(1);

        for (int i = 0; i < KEYS; i++) {
            put(table, random, "p" + i);
        }
        table.createView(RowFilter.all(), sort, new Viewport(0, WINDOW), direct);
        table.createView(RowFilter.all(), sort, new Viewport(0, WINDOW), subSink);
        scheduler.flush(1);
        assertEquals(direct.keys(), conflated.keys(), "window order at seed");

        for (int tick = 1; tick <= 200; tick++) {
            for (int i = 0; i < KEYS / 10; i++) {
                put(table, random, "p" + random.nextInt(KEYS));
            }
            scheduler.flush(1);
            assertEquals(direct.keys(), conflated.keys(), "window order after tick " + tick);
            assertEquals(direct.total(), conflated.total(), "total after tick " + tick);
            for (final RecordKey key : direct.keys()) {
                assertEquals(direct.fieldsOf(key), conflated.fieldsOf(key),
                        "fields for " + key + " after tick " + tick);
            }
        }
    }

    private static void put(final MaterializedTable table, final Random random, final String id) {
        table.apply(new RecordDelta.Upsert(RecordKey.of(id),
                FieldMap.builder().float64("cpu", random.nextDouble() * 100).build()));
    }
}
