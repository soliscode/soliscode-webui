/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The virtual-table runtime: source subscriptions drive the pipeline; the position-summary runs live. */
class VirtualTableTest {

    private static final VirtualTableSpec POSITION_SUMMARY = new VirtualTableSpec(
            "position-summary", "positions", List.of(
            new StageSpec.Filter("qty != 0"),
            new StageSpec.Join("quotes", List.of(new JoinOn("symbol", "symbol")), Map.of("last", "last")),
            new StageSpec.Derive(List.of(
                    new StageSpec.Derive.Column("mktValue", FieldType.DECIMAL, "double(qty) * last"))),
            new StageSpec.Aggregate(List.of("account", "symbol"), List.of(
                    AggregateSpec.of("qty", AggregateFn.SUM, "qty", AggregateType.LONG),
                    AggregateSpec.of("mktValue", AggregateFn.SUM, "mktValue", AggregateType.DECIMAL)))));

    private static final Map<String, Map<String, FieldType>> SCHEMAS = Map.of(
            "positions", Map.of("account", FieldType.STRING, "symbol", FieldType.STRING, "qty", FieldType.INT64),
            "quotes", Map.of("symbol", FieldType.STRING, "last", FieldType.FLOAT64));

    private final Map<RecordKey, FieldMap> output = new LinkedHashMap<>();

    @Test
    void runsThePositionSummaryLiveOverSourceSubscriptions() {
        final FakeSource source = new FakeSource();
        try (VirtualTable table = VirtualTable.instantiate(POSITION_SUMMARY, SCHEMAS, source,
                delta -> OperatorTestSupport.apply(output, delta))) {
            assertEquals("position-summary", table.id());
            assertEquals(2, source.openSubscriptions(), "subscribed to both source tables");

            source.push("quotes", quote("X", 100.0));
            source.push("positions", position("p1", "A", "X", 10));
            source.push("positions", position("p2", "A", "X", 5));
            source.push("positions", position("p3", "A", "Y", 0));   // filtered out

            assertEquals(1, output.size());
            final FieldMap group = output.values().iterator().next();
            assertEquals(15L, group.getLong("qty"));
            assertEquals(0, new BigDecimal("1500").compareTo(group.getDecimal("mktValue")));
        }
        assertEquals(0, source.openSubscriptions(), "close() drops the source subscriptions");
    }

    @Test
    void closeContinuesPastAFailingSubscription() {
        final VirtualTable.SourceSubscriber failingClose = (tableId, onDelta) -> () -> {
            throw new IllegalStateException("close boom");
        };
        final VirtualTable table = VirtualTable.instantiate(POSITION_SUMMARY, SCHEMAS, failingClose,
                delta -> { });
        table.close();   // must not propagate; both subscriptions are attempted
    }

    @Test
    void instantiateRollsBackWhenASubscriptionFails() {
        final FakeSource delegate = new FakeSource();
        final int[] calls = {0};
        final VirtualTable.SourceSubscriber failsOnSecond = (tableId, onDelta) -> {
            if (++calls[0] == 2) {
                throw new IllegalStateException("subscribe boom");
            }
            return delegate.subscribe(tableId, onDelta);
        };
        assertThrows(IllegalStateException.class, () -> VirtualTable.instantiate(
                POSITION_SUMMARY, SCHEMAS, failsOnSecond, delta -> { }));
        assertEquals(0, delegate.openSubscriptions(), "the first subscription is rolled back on failure");
    }

    @Test
    void dropsSourceDeltasArrivingAfterClose() {
        // A source that retains its consumer (e.g. an in-flight callback during teardown) must not reach
        // the pipeline once the table is closed.
        final VirtualTableSpec spec =
                new VirtualTableSpec("vt", "src", List.of(new StageSpec.Filter("qty != 0")));
        final Map<String, Map<String, FieldType>> schemas = Map.of("src", Map.of("qty", FieldType.INT64));
        final List<Consumer<RecordDelta>> captured = new ArrayList<>();
        final VirtualTable.SourceSubscriber capturing = (tableId, onDelta) -> {
            captured.add(onDelta);
            return () -> { };
        };

        final VirtualTable table = VirtualTable.instantiate(spec, schemas, capturing,
                delta -> OperatorTestSupport.apply(output, delta));
        table.close();
        captured.forEach(consumer -> consumer.accept(new RecordDelta.Upsert(RecordKey.of("r"),
                FieldMap.builder().int64("qty", 5).build())));

        assertEquals(0, output.size(), "deltas arriving after close are dropped");
    }

    private static RecordDelta quote(final String symbol, final double last) {
        return new RecordDelta.Upsert(RecordKey.of(symbol),
                FieldMap.builder().string("symbol", symbol).float64("last", last).build());
    }

    private static RecordDelta position(final String key, final String account, final String symbol,
            final long qty) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("account", account).string("symbol", symbol).int64("qty", qty).build());
    }
}
