/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The operator pipeline run as a DAG: the doc-07 position-summary shape — filter → join(quotes) →
 * derive(mktValue) → aggregate(account, symbol) — computed incrementally from positions + quotes deltas.
 */
class OperatorPipelineTest {

    private final Map<RecordKey, FieldMap> output = new LinkedHashMap<>();

    private OperatorPipeline positionSummary() {
        final List<PipelineStage> stages = List.of(
                new PipelineStage.Single(new FilterOperator(
                        row -> row.getLong("qty") != null && row.getLong("qty") != 0)),
                new PipelineStage.Join(new JoinOperator(
                        List.of(new JoinOn("symbol", "symbol")), Map.of("last", "last")), "quotes"),
                new PipelineStage.Single(new DeriveOperator(List.of(new DerivedColumn("mktValue", row -> {
                    final Long qty = row.getLong("qty");
                    final Long last = row.getLong("last");
                    return qty != null && last != null ? qty * last : null;
                })))),
                new PipelineStage.Single(new AggregateOperator(List.of("account", "symbol"), List.of(
                        AggregateSpec.of("qty", AggregateFn.SUM, "qty", AggregateType.LONG),
                        AggregateSpec.of("mktValue", AggregateFn.SUM, "mktValue", AggregateType.LONG)))));
        return new OperatorPipeline("positions", stages, delta -> OperatorTestSupport.apply(output, delta));
    }

    @Test
    void routesUnionInputsByPrecedenceAndFeedsTheDownstreamStage() {
        // union(a, b) → filter(v > 0): a is input 0 (the head), b is input 1 (an additional port).
        final List<PipelineStage> stages = List.of(
                new PipelineStage.Union(new UnionOperator(), List.of("b")),
                new PipelineStage.Single(new FilterOperator(
                        row -> row.getLong("v") != null && row.getLong("v") > 0)));
        final OperatorPipeline pipeline =
                new OperatorPipeline("a", stages, delta -> OperatorTestSupport.apply(output, delta));
        assertEquals(Set.of("a", "b"), pipeline.inputTables(), "the head plus the additional union input");

        pipeline.apply("b", new RecordDelta.Upsert(RecordKey.of("x"), row(9)));  // input 1
        pipeline.apply("b", new RecordDelta.Upsert(RecordKey.of("y"), row(0)));  // filtered out downstream
        pipeline.apply("a", new RecordDelta.Upsert(RecordKey.of("x"), row(5)));  // input 0 wins x

        assertEquals(5L, output.get(RecordKey.of("x")).getLong("v"),
                "input 'a' (precedence 0) wins the key and passes the downstream filter");
        assertFalse(output.containsKey(RecordKey.of("y")), "y (v=0) is filtered downstream of the union");
    }

    private static FieldMap row(final long v) {
        return FieldMap.builder().int64("v", v).build();
    }

    @Test
    void computesThePositionSummaryFromPositionsAndQuotes() {
        final OperatorPipeline pipeline = positionSummary();
        assertEquals(Set.of("positions", "quotes"), pipeline.inputTables());

        pipeline.apply("quotes", quote("X", 100));
        pipeline.apply("quotes", quote("Y", 50));
        pipeline.apply("positions", position("p1", "A", "X", 10));
        pipeline.apply("positions", position("p2", "A", "X", 5));
        pipeline.apply("positions", position("p3", "A", "Y", 0));   // qty == 0 ⇒ filtered out
        pipeline.apply("unrelated", quote("Z", 1));                  // unknown table ⇒ ignored

        assertEquals(1, output.size(), "the zero-qty position is filtered, so there is no (A,Y) group");
        final FieldMap group = byAccountSymbol().get("A|X");
        assertEquals(15L, group.getLong("qty"), "summed quantity for (A, X)");
        assertEquals(1500L, group.getLong("mktValue"), "10*100 + 5*100");
    }

    @Test
    void aQuoteUpdateReaggregatesMarketValue() {
        final OperatorPipeline pipeline = positionSummary();
        pipeline.apply("quotes", quote("X", 100));
        pipeline.apply("positions", position("p1", "A", "X", 10));
        pipeline.apply("positions", position("p2", "A", "X", 5));
        assertEquals(1500L, byAccountSymbol().get("A|X").getLong("mktValue"));

        pipeline.apply("quotes", quote("X", 200));   // re-enriches p1,p2 → re-derives → re-aggregates
        final FieldMap group = byAccountSymbol().get("A|X");
        assertEquals(3000L, group.getLong("mktValue"), "10*200 + 5*200");
        assertEquals(15L, group.getLong("qty"), "quantity is unchanged by a price move");
    }

    @Test
    void deliversASharedRightTableToEveryJoinThatUsesIt() {
        // Two joins look up the same "ref" table (selecting different columns); a ref delta must reach both.
        final JoinOperator joinA = new JoinOperator(List.of(new JoinOn("k", "k")), Map.of("a", "a"));
        final JoinOperator joinB = new JoinOperator(List.of(new JoinOn("k", "k")), Map.of("b", "b"));
        final OperatorPipeline pipeline = new OperatorPipeline("main",
                List.of(new PipelineStage.Join(joinA, "ref"), new PipelineStage.Join(joinB, "ref")),
                delta -> OperatorTestSupport.apply(output, delta));
        assertEquals(Set.of("main", "ref"), pipeline.inputTables());

        pipeline.apply("ref", new RecordDelta.Upsert(RecordKey.of("k1"),
                FieldMap.builder().string("k", "k1").int64("a", 1).int64("b", 2).build()));
        pipeline.apply("main", new RecordDelta.Upsert(RecordKey.of("m1"),
                FieldMap.builder().string("k", "k1").build()));

        final FieldMap row = output.get(RecordKey.of("m1"));
        assertEquals(1L, row.getLong("a"), "first join enriched from the shared table");
        assertEquals(2L, row.getLong("b"), "second join also enriched from the shared table");
    }

    private Map<String, FieldMap> byAccountSymbol() {
        final Map<String, FieldMap> byKey = new LinkedHashMap<>();
        for (final FieldMap row : output.values()) {
            byKey.put(row.getString("account") + "|" + row.getString("symbol"), row);
        }
        return byKey;
    }

    private static RecordDelta quote(final String symbol, final long last) {
        return new RecordDelta.Upsert(RecordKey.of(symbol),
                FieldMap.builder().string("symbol", symbol).int64("last", last).build());
    }

    private static RecordDelta position(final String key, final String account, final String symbol,
            final long qty) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("account", account).string("symbol", symbol).int64("qty", qty).build());
    }
}
