/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Builds operator pipelines from typed virtual-table specs: position-summary, type conversion, errors. */
class VirtualTablePipelineFactoryTest {

    private final Map<RecordKey, FieldMap> output = new LinkedHashMap<>();
    private final OperatorSink sink = delta -> OperatorTestSupport.apply(output, delta);

    @Test
    void buildsAndRunsThePositionSummary() {
        final VirtualTableSpec spec = new VirtualTableSpec("position-summary", "positions", List.of(
                new StageSpec.Filter("qty != 0"),
                new StageSpec.Join("quotes", List.of(new JoinOn("symbol", "symbol")), Map.of("last", "last")),
                new StageSpec.Derive(List.of(
                        new StageSpec.Derive.Column("mktValue", FieldType.DECIMAL, "double(qty) * last"))),
                new StageSpec.Aggregate(List.of("account", "symbol"), List.of(
                        AggregateSpec.of("qty", AggregateFn.SUM, "qty", AggregateType.LONG),
                        AggregateSpec.of("mktValue", AggregateFn.SUM, "mktValue", AggregateType.DECIMAL)))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "positions", Map.of("account", FieldType.STRING, "symbol", FieldType.STRING, "qty", FieldType.INT64),
                "quotes", Map.of("symbol", FieldType.STRING, "last", FieldType.FLOAT64));

        final OperatorPipeline pipeline = VirtualTablePipelineFactory.build(spec, schemas, sink);
        pipeline.apply("quotes", quote("X", 100.0));
        pipeline.apply("positions", position("p1", "A", "X", 10));
        pipeline.apply("positions", position("p2", "A", "X", 5));
        pipeline.apply("positions", position("p3", "A", "Y", 0));   // filtered out

        assertEquals(1, output.size());
        final FieldMap group = output.values().iterator().next();
        assertEquals("A", group.getString("account"));
        assertEquals("X", group.getString("symbol"));
        assertEquals(15L, group.getLong("qty"));
        assertEquals(0, new BigDecimal("1500").compareTo(group.getDecimal("mktValue")), "10*100 + 5*100");
    }

    @Test
    void convertsDerivedResultsToEachDeclaredCarrierType() {
        final VirtualTableSpec spec = new VirtualTableSpec("derived", "t", List.of(new StageSpec.Derive(List.of(
                new StageSpec.Derive.Column("i2", FieldType.INT64, "a * 2"),
                new StageSpec.Derive.Column("f2", FieldType.FLOAT64, "f * 2.0"),
                new StageSpec.Derive.Column("su", FieldType.STRING, "s + '!'"),
                new StageSpec.Derive.Column("bn", FieldType.BOOL, "!b"),
                new StageSpec.Derive.Column("dFromLong", FieldType.DECIMAL, "a"),
                new StageSpec.Derive.Column("dFromDouble", FieldType.DECIMAL, "d * 2.0")))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of(
                "a", FieldType.INT64, "f", FieldType.FLOAT64, "s", FieldType.STRING,
                "b", FieldType.BOOL, "d", FieldType.DECIMAL));

        VirtualTablePipelineFactory.build(spec, schemas, sink).apply("t",
                new RecordDelta.Upsert(RecordKey.of("r1"), FieldMap.builder()
                        .int64("a", 3).float64("f", 1.5).string("s", "x").bool("b", false)
                        .decimal("d", new BigDecimal("2.00")).build()));

        final FieldMap row = output.get(RecordKey.of("r1"));
        assertEquals(6L, row.getLong("i2"));
        assertEquals(3.0, row.getDouble("f2"));
        assertEquals("x!", row.getString("su"));
        assertEquals(true, row.getBool("bn"));
        assertEquals(0, new BigDecimal("3").compareTo(row.getDecimal("dFromLong")));
        assertEquals(0, new BigDecimal("4").compareTo(row.getDecimal("dFromDouble")));
    }

    @Test
    void aggregateOutputSchemaUsesEachDeclaredCarrier() {
        // Exercises the LONG/DOUBLE/DECIMAL carrier mapping for the aggregate output schema.
        final VirtualTableSpec spec = new VirtualTableSpec("agg", "t", List.of(new StageSpec.Aggregate(
                List.of("g"), List.of(
                        AggregateSpec.count("n"),
                        AggregateSpec.of("avg", AggregateFn.AVG, "v", AggregateType.DOUBLE),
                        AggregateSpec.of("sum", AggregateFn.SUM, "v", AggregateType.DECIMAL)))));
        final Map<String, Map<String, FieldType>> schemas =
                Map.of("t", Map.of("g", FieldType.STRING, "v", FieldType.INT64));
        // Building must succeed (carrier mapping covers all three aggregate types).
        VirtualTablePipelineFactory.build(spec, schemas, sink);
    }

    @Test
    void indexedAggregatesPublishTheInputTypeAndAcceptNonNumericInputs() {
        // The runtime half of the schema the parser publishes to clients — the two must agree, and
        // a `last` over a STRING must compile (the numeric-input rule governs sum/avg only, #135).
        final VirtualTableSpec spec = new VirtualTableSpec("agg", "t", List.of(new StageSpec.Aggregate(
                List.of("g"), List.of(
                        AggregateSpec.indexed("v", AggregateFn.LAST, "v", "t", FieldType.INT64),
                        AggregateSpec.indexed("s", AggregateFn.LAST, "s", null, FieldType.STRING),
                        AggregateSpec.indexed("hi", AggregateFn.MAX, "v", null, FieldType.INT64)))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of("g", FieldType.STRING,
                "v", FieldType.INT64, "s", FieldType.STRING, "t", FieldType.TIMESTAMP));

        final VirtualTablePipelineFactory.CompiledPipeline compiled =
                VirtualTablePipelineFactory.compile(spec, schemas, sink);
        assertEquals(FieldType.INT64, compiled.outputSchema().get("v"));
        assertEquals(FieldType.STRING, compiled.outputSchema().get("s"));
        assertEquals(FieldType.INT64, compiled.outputSchema().get("hi"));
    }

    @Test
    void anIndexedAggregateWhoseByColumnIsMissingFromTheStageSchemaIsRejected() {
        final VirtualTableSpec spec = new VirtualTableSpec("agg", "t", List.of(new StageSpec.Aggregate(
                List.of("g"), List.of(
                        AggregateSpec.indexed("v", AggregateFn.LAST, "v", "nosuch", FieldType.INT64)))));
        final Map<String, Map<String, FieldType>> schemas =
                Map.of("t", Map.of("g", FieldType.STRING, "v", FieldType.INT64));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.compile(spec, schemas, sink));
    }

    @Test
    void projectNarrowsTheSchemaAndRowsToTheSelectedColumns() {
        final VirtualTableSpec spec = new VirtualTableSpec("proj", "t", List.of(
                new StageSpec.Project(List.of("a", "c"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t",
                Map.of("a", FieldType.INT64, "b", FieldType.STRING, "c", FieldType.BOOL));

        final VirtualTablePipelineFactory.CompiledPipeline compiled =
                VirtualTablePipelineFactory.compile(spec, schemas, sink);
        // Narrowed AND in the projected order (LinkedHashMap copy, not Map.copyOf — SUBSCRIBED is ordered).
        assertEquals(List.of("a", "c"), List.copyOf(compiled.outputSchema().keySet()));

        compiled.pipeline().apply("t", new RecordDelta.Upsert(RecordKey.of("r1"),
                FieldMap.builder().int64("a", 1).string("b", "drop").bool("c", true).build()));
        final FieldMap row = output.get(RecordKey.of("r1"));
        assertEquals(1L, row.getLong("a"));
        assertEquals(true, row.getBool("c"));
        assertNull(row.get("b"), "the unselected column is dropped from the projected row");
    }

    @Test
    void anUnsupportedTypeColumnPassesThroughFilterAndDeriveWithoutBlockingTheExpression() {
        // A timestamp column no longer poisons the expression stages (it just isn't a CEL variable): a filter
        // over the source compiles, and a derive compiles and KEEPS the timestamp in the output schema
        // (servable, just not usable inside an expression) — removing the leading-project workaround.
        final VirtualTableSpec spec = new VirtualTableSpec("live", "t", List.of(
                new StageSpec.Filter("bid > 0"),
                new StageSpec.Derive(List.of(new StageSpec.Derive.Column("mid", FieldType.INT64, "bid + ask")))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of(
                "k", FieldType.STRING, "bid", FieldType.INT64, "ask", FieldType.INT64, "ts", FieldType.TIMESTAMP));

        final VirtualTablePipelineFactory.CompiledPipeline compiled =
                VirtualTablePipelineFactory.compile(spec, schemas, sink);
        assertTrue(compiled.outputSchema().containsKey("ts"), "the timestamp column passes through to the output");
        assertEquals(FieldType.INT64, compiled.outputSchema().get("mid"), "the derived column is appended");

        compiled.pipeline().apply("t", new RecordDelta.Upsert(RecordKey.of("r1"),
                FieldMap.builder().string("k", "r1").int64("bid", 3).int64("ask", 4).build()));
        assertEquals(7L, output.get(RecordKey.of("r1")).getLong("mid"), "the derive computed bid + ask");
    }

    @Test
    void unionMergesSchemaAlignedInputsKeepingTheHeadSchemaAndPrecedence() {
        final VirtualTableSpec spec = new VirtualTableSpec("u", "a", List.of(
                new StageSpec.Union(List.of("a", "b"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "a", Map.of("k", FieldType.STRING, "v", FieldType.INT64),
                "b", Map.of("k", FieldType.STRING, "v", FieldType.INT64));

        final VirtualTablePipelineFactory.CompiledPipeline compiled =
                VirtualTablePipelineFactory.compile(spec, schemas, sink);
        assertEquals(Map.of("k", FieldType.STRING, "v", FieldType.INT64), compiled.outputSchema(),
                "the merged output keeps the head input's schema");

        compiled.pipeline().apply("b", new RecordDelta.Upsert(RecordKey.of("x"),
                FieldMap.builder().string("k", "x").int64("v", 99).build()));
        compiled.pipeline().apply("a", new RecordDelta.Upsert(RecordKey.of("x"),
                FieldMap.builder().string("k", "x").int64("v", 1).build()));
        assertEquals(1L, output.get(RecordKey.of("x")).getLong("v"), "input 'a' (precedence 0) wins the key");
    }

    @Test
    void rejectsAUnionInputThatIsNotSchemaAligned() {
        final VirtualTableSpec spec = new VirtualTableSpec("u", "a", List.of(
                new StageSpec.Union(List.of("a", "b"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "a", Map.of("k", FieldType.STRING, "v", FieldType.INT64),
                "b", Map.of("k", FieldType.STRING, "v", FieldType.STRING)); // v type differs
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsAUnionWhoseFirstInputIsNotTheSourceTable() {
        // inputs[0] is wired as the chain head, so it must equal the pipeline source table.
        final VirtualTableSpec spec = new VirtualTableSpec("u", "a", List.of(
                new StageSpec.Union(List.of("b", "c"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "a", Map.of("k", FieldType.STRING), "b", Map.of("k", FieldType.STRING),
                "c", Map.of("k", FieldType.STRING));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void aUnionStageRejectsDuplicateInputsAtConstruction() {
        // A repeated input would wire the same table to two precedence slots — rejected at the type level.
        assertThrows(IllegalArgumentException.class, () -> new StageSpec.Union(List.of("a", "a")));
    }

    @Test
    void rejectsAUnionThatIsNotTheHeadStage() {
        final VirtualTableSpec spec = new VirtualTableSpec("u", "a", List.of(
                new StageSpec.Filter("true"), new StageSpec.Union(List.of("a", "b"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "a", Map.of("k", FieldType.STRING), "b", Map.of("k", FieldType.STRING));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsAProjectionOfAMissingColumn() {
        final VirtualTableSpec spec = new VirtualTableSpec("proj", "t", List.of(
                new StageSpec.Project(List.of("a", "nope"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of("a", FieldType.INT64));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsANonBooleanFilterAtConstruction() {
        // "a + 1" is INT, not a predicate — caught at construction now, not on the first row (#45).
        final VirtualTableSpec spec = new VirtualTableSpec("f", "t", List.of(new StageSpec.Filter("a + 1")));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of("a", FieldType.INT64));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsEachDerivedCarrierWhoseResultDoesNotFit() {
        // Each carrier rejects a result of the wrong kind at construction (mirrors convert()'s casts): a
        // ClassCastException on the first row becomes a publish-time rejection instead (#45).
        assertDeriveRejected(FieldType.INT64, "d"); //   int64  ← double
        assertDeriveRejected(FieldType.FLOAT64, "n"); // float64 ← int
        assertDeriveRejected(FieldType.DECIMAL, "s"); // decimal ← string
        assertDeriveRejected(FieldType.STRING, "n"); //  string ← int
        assertDeriveRejected(FieldType.BOOL, "n"); //    bool    ← int
        // An UNSIGNED result has no signed carrier (it would wrap): an int64 column needs an explicit int(...)
        // cast, so a bare uint() result is rejected rather than silently narrowed.
        assertDeriveRejected(FieldType.INT64, "uint(n)");
    }

    @Test
    void allowsANullDerivedResult() {
        // convert() yields null for any carrier and DeriveOperator omits it — so a null-typed derive builds
        // (parity with runtime) and the column is simply absent from the row.
        final VirtualTableSpec spec = new VirtualTableSpec("d", "t", List.of(new StageSpec.Derive(List.of(
                new StageSpec.Derive.Column("maybe", FieldType.STRING, "null"),
                new StageSpec.Derive.Column("keep", FieldType.INT64, "a")))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of("a", FieldType.INT64));
        VirtualTablePipelineFactory.build(spec, schemas, sink).apply("t",
                new RecordDelta.Upsert(RecordKey.of("r1"), FieldMap.builder().int64("a", 7).build()));
        final FieldMap row = output.get(RecordKey.of("r1"));
        assertEquals(7L, row.getLong("keep"));
        assertNull(row.get("maybe"), "a null derived result is omitted, not carried");
    }

    private void assertDeriveRejected(final FieldType carrier, final String expr) {
        final VirtualTableSpec spec = new VirtualTableSpec("d", "t", List.of(new StageSpec.Derive(List.of(
                new StageSpec.Derive.Column("x", carrier, expr)))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of(
                "n", FieldType.INT64, "d", FieldType.FLOAT64, "s", FieldType.STRING));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink),
                () -> carrier + " should reject a '" + expr + "' result");
    }

    @Test
    void rejectsADerivedTypeThatCannotBeConverted() {
        final VirtualTableSpec spec = new VirtualTableSpec("bad", "t", List.of(new StageSpec.Derive(List.of(
                new StageSpec.Derive.Column("ts", FieldType.TIMESTAMP, "a")))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of("a", FieldType.INT64));
        // A derived column whose declared carrier can't hold the CEL result is now rejected at CONSTRUCTION
        // (it was a first-row runtime failure) — the publish-time type-check (#45) relies on build() catching it.
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsAMissingTableSchema() {
        final VirtualTableSpec spec =
                new VirtualTableSpec("x", "missing", List.of(new StageSpec.Filter("true")));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, Map.of(), sink));
    }

    @Test
    void rejectsAMissingJoinColumn() {
        final VirtualTableSpec spec = new VirtualTableSpec("x", "t", List.of(
                new StageSpec.Join("ref", List.of(new JoinOn("k", "k")), Map.of("v", "nope"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "t", Map.of("k", FieldType.STRING), "ref", Map.of("k", FieldType.STRING));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsAJoinKeyColumnMissingFromTheLeft() {
        final VirtualTableSpec spec = new VirtualTableSpec("x", "t", List.of(
                new StageSpec.Join("ref", List.of(new JoinOn("missing", "k")), Map.of("v", "v"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "t", Map.of("k", FieldType.STRING),
                "ref", Map.of("k", FieldType.STRING, "v", FieldType.INT64));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsAJoinKeyTypeMismatch() {
        final VirtualTableSpec spec = new VirtualTableSpec("x", "t", List.of(
                new StageSpec.Join("ref", List.of(new JoinOn("k", "k")), Map.of("v", "v"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "t", Map.of("k", FieldType.STRING),
                "ref", Map.of("k", FieldType.INT64, "v", FieldType.INT64));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsAJoinSelectThatCollidesWithAnExistingColumn() {
        final VirtualTableSpec spec = new VirtualTableSpec("x", "t", List.of(
                new StageSpec.Join("ref", List.of(new JoinOn("k", "k")), Map.of("v", "v"))));
        final Map<String, Map<String, FieldType>> schemas = Map.of(
                "t", Map.of("k", FieldType.STRING, "v", FieldType.INT64),     // 'v' already present on the left
                "ref", Map.of("k", FieldType.STRING, "v", FieldType.INT64));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsANonNumericAggregateInput() {
        final VirtualTableSpec spec = new VirtualTableSpec("x", "t", List.of(new StageSpec.Aggregate(
                List.of("g"), List.of(AggregateSpec.of("s", AggregateFn.SUM, "s", AggregateType.LONG)))));
        final Map<String, Map<String, FieldType>> schemas =
                Map.of("t", Map.of("g", FieldType.STRING, "s", FieldType.STRING));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
    }

    @Test
    void rejectsAMissingAggregateInput() {
        final VirtualTableSpec spec = new VirtualTableSpec("x", "t", List.of(new StageSpec.Aggregate(
                List.of("g"), List.of(AggregateSpec.of("m", AggregateFn.SUM, "missing", AggregateType.LONG)))));
        final Map<String, Map<String, FieldType>> schemas = Map.of("t", Map.of("g", FieldType.STRING));
        assertThrows(IllegalArgumentException.class,
                () -> VirtualTablePipelineFactory.build(spec, schemas, sink));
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
