/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The shape the existing property tests do not reach: a table an order of magnitude LARGER than its
 * window, churning the sort key of many rows per tick (#166 — the demo-system processes grid, ~500
 * processes in a 50-row viewport, re-ranked on every sampler tick).
 *
 * <p>{@code ViewEnginePropertyTest} and {@code ConflationPropertyTest} both generate 12 keys into a
 * viewport of up to 8, so a row crossing the window boundary is incidental. Here it is the dominant
 * event — which is what actually exercises {@link ViewInstance}'s boundary-only recompute, the
 * optimisation that decides whether a change is window-relevant at all.
 */
class ViewInstanceScaleTest {

    private static final int KEYS = 500;
    private static final int WINDOW = 50;
    private static final List<SortKey> SORT = List.of(SortKey.desc("cpu"));

    @Test
    void aWindowMuchSmallerThanTheTableStaysInRankOrderUnderChurn() {
        final MaterializedTable table = new MaterializedTable("processes");
        final Map<RecordKey, FieldMap> state = new HashMap<>();
        final Random random = new Random(20260902L);

        for (int i = 0; i < KEYS; i++) {
            put(table, state, "p" + i, random.nextDouble() * 100);
        }

        final WindowModel client = new WindowModel();
        table.createView(RowFilter.all(), SORT, new Viewport(0, WINDOW), client);
        assertOrder(state, client, 0);

        // Each tick re-samples a tenth of the processes, as the OSHI sampler does: most of the churn
        // is outside the window, and rows cross the boundary in both directions.
        for (int tick = 1; tick <= 200; tick++) {
            for (int i = 0; i < KEYS / 10; i++) {
                put(table, state, "p" + random.nextInt(KEYS), random.nextDouble() * 100);
            }
            assertOrder(state, client, tick);
        }
    }

    private static void put(final MaterializedTable table, final Map<RecordKey, FieldMap> state,
            final String id, final double cpu) {
        final RecordKey key = RecordKey.of(id);
        final FieldMap fields = FieldMap.builder().float64("cpu", cpu).build();
        state.put(key, fields);
        table.apply(new RecordDelta.Upsert(key, fields));
    }

    private static void assertOrder(final Map<RecordKey, FieldMap> state, final WindowModel client,
            final int tick) {
        final List<RecordKey> expected = state.entrySet().stream()
                .map(e -> new Row(e.getKey(), e.getValue()))
                .sorted(new RowComparator(SORT))
                .limit(WINDOW)
                .map(Row::key)
                .collect(Collectors.toList());
        assertEquals(expected, client.keys(), "window order after tick " + tick);
    }
}
