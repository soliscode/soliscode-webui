/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Parses doc-07 virtual-table JSON into a resolved catalog: gaps, carrier inference, DAG, rejections (#45). */
class VirtualTableSpecParserTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static VirtualTableCatalog parse(final String json) {
        try {
            final JsonNode root = MAPPER.readTree(json);
            final VirtualTableCatalog catalog = VirtualTableSpecParser.parse(root);
            // #188 made `parse` record a refusal PER TABLE instead of throwing on the first one.
            // These cases assert "this document is refused, with this message", which is still
            // exactly what they assert — so the helper translates the new representation into the
            // old assertion rather than reshaping every call site. A test that wants to see the
            // per-table map asks the catalog directly.
            if (!catalog.refusals().isEmpty()) {
                throw new IllegalArgumentException(String.join("; ", catalog.refusals().values()));
            }
            return catalog;
        } catch (final com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void compilesThePositionSummaryFromTheDoc07Shape() {
        final VirtualTableCatalog catalog = parse("""
            { "tables": [
              { "id": "positions", "type": "source", "source": "s", "key": ["account", "symbol"],
                "columns": [ {"id":"account","type":"string"}, {"id":"symbol","type":"string"},
                             {"id":"qty","type":"int64"} ] },
              { "id": "quotes", "type": "source", "source": "s", "key": ["symbol"],
                "columns": [ {"id":"symbol","type":"string"}, {"id":"last","type":"float64"} ] },
              { "id": "position-summary", "type": "virtual", "key": ["account", "symbol"],
                "pipeline": [
                  { "op": "filter", "input": "positions", "expr": "qty != 0" },
                  { "op": "join", "right": "quotes", "on": {"symbol":"symbol"}, "select": {"last":"last"} },
                  { "op": "derive", "columns": [ {"id":"mktValue","type":"decimal","expr":"double(qty) * last"} ] },
                  { "op": "aggregate", "groupBy": ["account","symbol"],
                    "aggregates": [ {"id":"qty","fn":"sum","of":"qty"},
                                    {"id":"mktValue","fn":"sum","of":"mktValue"} ] }
                ] }
            ] }""");

        final VirtualTableCatalog.Compiled vt = catalog.virtualTables().get("position-summary");
        assertEquals("positions", vt.spec().sourceTable());
        assertEquals(4, vt.spec().pipeline().size());
        assertEquals(List.of("account", "symbol"), vt.key());
        assertEquals(Set.of("positions", "quotes"), vt.immediateInputs());
        assertEquals(Set.of("positions", "quotes"), vt.physicalSourceClosure());
        // Output = group-by columns + the aggregates, carriers inferred from the input types.
        assertEquals(Map.of("account", FieldType.STRING, "symbol", FieldType.STRING,
                "qty", FieldType.INT64, "mktValue", FieldType.DECIMAL), vt.outputSchema());
        // And in order (SUBSCRIBED is ordered): group-by columns first, then the aggregates.
        assertEquals(List.of("account", "symbol", "qty", "mktValue"),
                List.copyOf(vt.outputSchema().keySet()));
    }

    /**
     * #135/#136: the current-value-over-history shape. The indexed aggregates publish the INPUT
     * column's own type — this schema is the CLIENT-visible one (SUBSCRIBED), so it must agree with
     * the runtime schema the pipeline factory builds. Parsing this used to NPE, because an indexed
     * spec carries no numeric AggregateType.
     */
    @Test
    void indexedAggregatesPublishTheInputColumnsOwnType() {
        final VirtualTableCatalog catalog = parse("""
            { "tables": [
              { "id": "samples", "type": "source", "source": "s", "key": ["core","t"],
                "columns": [ {"id":"core","type":"string"}, {"id":"t","type":"timestamp"},
                             {"id":"pct","type":"float64"}, {"id":"status","type":"string"} ] },
              { "id": "current", "type": "virtual", "key": ["core"],
                "pipeline": [
                  { "op": "aggregate", "input": "samples", "groupBy": ["core"],
                    "aggregates": [ {"id":"pct","fn":"last","of":"pct","by":"t"},
                                    {"id":"status","fn":"last","of":"status","by":"t"},
                                    {"id":"peak","fn":"max","of":"pct"},
                                    {"id":"seen","fn":"count"} ] } ] }
            ] }""");

        final VirtualTableCatalog.Compiled vt = catalog.virtualTables().get("current");
        assertEquals(List.of("core"), vt.key());
        // A `last` of a STRING is legal — indexed aggregates pass the value through, so the
        // numeric-input rule that governs sum/avg does not apply to them.
        assertEquals(Map.of("core", FieldType.STRING, "pct", FieldType.FLOAT64,
                "status", FieldType.STRING, "peak", FieldType.FLOAT64, "seen", FieldType.INT64),
                vt.outputSchema());
    }

    @Test
    void anIndexedAggregateWhoseByColumnIsNotInScopeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "samples", "type": "source", "source": "s", "key": ["core"],
                "columns": [ {"id":"core","type":"string"}, {"id":"pct","type":"float64"} ] },
              { "id": "current", "type": "virtual", "key": ["core"],
                "pipeline": [
                  { "op": "aggregate", "input": "samples", "groupBy": ["core"],
                    "aggregates": [ {"id":"pct","fn":"last","of":"pct","by":"nosuch"} ] } ] }
            ] }"""));
    }

    @Test
    void byIsRejectedOnANonLastAggregate() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "samples", "type": "source", "source": "s", "key": ["core"],
                "columns": [ {"id":"core","type":"string"}, {"id":"t","type":"timestamp"},
                             {"id":"pct","type":"float64"} ] },
              { "id": "current", "type": "virtual", "key": ["core"],
                "pipeline": [
                  { "op": "aggregate", "input": "samples", "groupBy": ["core"],
                    "aggregates": [ {"id":"pct","fn":"max","of":"pct","by":"t"} ] } ] }
            ] }"""));
    }

    @Test
    void ignoresAStrayRightFieldOutsideAJoin() {
        // A `right` on a non-join op is not a dependency (it must not inflate inputs / block resolution).
        final VirtualTableCatalog catalog = parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"} ] },
              { "id": "v", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "t", "right": "ghost", "expr": "true" } ] }
            ] }""");
        assertEquals(Set.of("t"), catalog.virtualTables().get("v").immediateInputs());
    }

    @Test
    void infersEachAggregateCarrierFromItsInputType() {
        final VirtualTableCatalog catalog = parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["g"],
                "columns": [ {"id":"g","type":"string"}, {"id":"i","type":"int64"},
                             {"id":"f","type":"float64"}, {"id":"d","type":"decimal"} ] },
              { "id": "agg", "type": "virtual", "key": ["g"],
                "pipeline": [ { "op": "aggregate", "input": "t", "groupBy": ["g"],
                  "aggregates": [ {"id":"n","fn":"count"},
                                  {"id":"si","fn":"sum","of":"i"}, {"id":"sf","fn":"sum","of":"f"},
                                  {"id":"sd","fn":"sum","of":"d"},
                                  {"id":"ai","fn":"avg","of":"i"}, {"id":"ad","fn":"avg","of":"d"} ] } ] }
            ] }""");

        final Map<String, FieldType> out = catalog.virtualTables().get("agg").outputSchema();
        assertEquals(FieldType.INT64, out.get("n"), "COUNT is int64");
        assertEquals(FieldType.INT64, out.get("si"), "SUM(int64) stays int64");
        assertEquals(FieldType.FLOAT64, out.get("sf"), "SUM(float64) stays float64");
        assertEquals(FieldType.DECIMAL, out.get("sd"), "SUM(decimal) stays decimal");
        assertEquals(FieldType.FLOAT64, out.get("ai"), "AVG(int64) widens to float64");
        assertEquals(FieldType.DECIMAL, out.get("ad"), "AVG(decimal) stays decimal");
    }

    @Test
    void resolvesAVirtualTableThatReadsAnotherVirtualTable() {
        final VirtualTableCatalog catalog = parse("""
            { "tables": [
              { "id": "src", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"}, {"id":"v","type":"int64"} ] },
              { "id": "mid", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "src", "expr": "v > 0" } ] },
              { "id": "top", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "derive", "input": "mid",
                  "columns": [ {"id":"vv","type":"int64","expr":"v * 2"} ] } ] }
            ] }""");

        final VirtualTableCatalog.Compiled top = catalog.virtualTables().get("top");
        assertEquals("mid", top.spec().sourceTable());
        assertEquals(Set.of("mid"), top.immediateInputs());
        // Demand closure reaches the physical source through the intermediate virtual table.
        assertEquals(Set.of("src"), top.physicalSourceClosure());
        assertTrue(top.outputSchema().containsKey("vv"), "the derived column is in the output schema");
    }

    @Test
    void compilesAUnionOfSchemaAlignedSources() {
        final VirtualTableCatalog catalog = parse("""
            { "tables": [
              { "id":"eu", "type":"source", "source":"s", "key":["id"],
                "columns":[{"id":"id","type":"string"},{"id":"px","type":"decimal"}] },
              { "id":"us", "type":"source", "source":"s", "key":["id"],
                "columns":[{"id":"id","type":"string"},{"id":"px","type":"decimal"}] },
              { "id":"all-quotes", "type":"virtual", "key":["id"],
                "pipeline":[ {"op":"union","inputs":["eu","us"]} ] }
            ] }""");

        final VirtualTableCatalog.Compiled vt = catalog.virtualTables().get("all-quotes");
        assertEquals("eu", vt.spec().sourceTable(), "the first union input is the source head");
        assertEquals(Set.of("eu", "us"), vt.immediateInputs());
        assertEquals(Set.of("eu", "us"), vt.physicalSourceClosure());
        assertEquals(Map.of("id", FieldType.STRING, "px", FieldType.DECIMAL), vt.outputSchema());
        assertEquals(List.of("id"), vt.key());
    }

    @Test
    void aUnionInputMayBeAnotherVirtualTable() {
        final VirtualTableCatalog catalog = parse("""
            { "tables": [
              { "id":"src", "type":"source", "source":"s", "key":["id"],
                "columns":[{"id":"id","type":"string"},{"id":"v","type":"int64"}] },
              { "id":"filtered", "type":"virtual", "key":["id"],
                "pipeline":[ {"op":"filter","input":"src","expr":"v > 0"} ] },
              { "id":"merged", "type":"virtual", "key":["id"],
                "pipeline":[ {"op":"union","inputs":["src","filtered"]} ] }
            ] }""");

        final VirtualTableCatalog.Compiled merged = catalog.virtualTables().get("merged");
        assertEquals(Set.of("src", "filtered"), merged.immediateInputs());
        assertEquals(Set.of("src"), merged.physicalSourceClosure(),
                "the closure reaches the physical source through the virtual-table input");
    }

    @Test
    void rejectsAUnionWithFewerThanTwoInputs() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id":"a", "type":"source", "source":"s", "key":["id"], "columns":[{"id":"id","type":"string"}] },
              { "id":"u", "type":"virtual", "key":["id"], "pipeline":[ {"op":"union","inputs":["a"]} ] }
            ] }"""));
    }

    @Test
    void rejectsAUnionWithDuplicateInputs() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id":"a", "type":"source", "source":"s", "key":["id"], "columns":[{"id":"id","type":"string"}] },
              { "id":"u", "type":"virtual", "key":["id"], "pipeline":[ {"op":"union","inputs":["a","a"]} ] }
            ] }"""));
    }

    @Test
    void rejectsAUnionWithMismatchedColumnTypes() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id":"a", "type":"source", "source":"s", "key":["id"],
                "columns":[{"id":"id","type":"string"},{"id":"v","type":"int64"}] },
              { "id":"b", "type":"source", "source":"s", "key":["id"],
                "columns":[{"id":"id","type":"string"},{"id":"v","type":"string"}] },
              { "id":"u", "type":"virtual", "key":["id"], "pipeline":[ {"op":"union","inputs":["a","b"]} ] }
            ] }"""));
    }

    @Test
    void rejectsAUnionWhoseInputsHaveDifferentKeys() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id":"a", "type":"source", "source":"s", "key":["id"],
                "columns":[{"id":"id","type":"string"},{"id":"k2","type":"string"},{"id":"v","type":"int64"}] },
              { "id":"b", "type":"source", "source":"s", "key":["k2"],
                "columns":[{"id":"id","type":"string"},{"id":"k2","type":"string"},{"id":"v","type":"int64"}] },
              { "id":"u", "type":"virtual", "key":["id"], "pipeline":[ {"op":"union","inputs":["a","b"]} ] }
            ] }"""));
    }

    @Test
    void rejectsAUnionThatIsNotTheHeadStage() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id":"a", "type":"source", "source":"s", "key":["id"], "columns":[{"id":"id","type":"string"}] },
              { "id":"b", "type":"source", "source":"s", "key":["id"], "columns":[{"id":"id","type":"string"}] },
              { "id":"u", "type":"virtual", "key":["id"],
                "pipeline":[ {"op":"filter","input":"a","expr":"true"}, {"op":"union","inputs":["a","b"]} ] }
            ] }"""));
    }

    @Test
    void rejectsAnInputOnANonHeadStage() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"} ] },
              { "id": "v", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "t", "expr": "true" },
                              { "op": "filter", "input": "t", "expr": "true" } ] }
            ] }"""));
    }

    @Test
    void rejectsAnUnknownSourceTable() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "v", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "missing", "expr": "true" } ] }
            ] }"""));
    }

    @Test
    void rejectsANonNumericAggregateInput() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["g"],
                "columns": [ {"id":"g","type":"string"} ] },
              { "id": "v", "type": "virtual", "key": ["g"],
                "pipeline": [ { "op": "aggregate", "input": "t", "groupBy": ["g"],
                  "aggregates": [ {"id":"x","fn":"sum","of":"g"} ] } ] }
            ] }"""));
    }

    @Test
    void rejectsAKeyColumnProjectedOutOfTheOutputSchema() {
        // The key matches the source key but a project dropped it — the output can't be keyed by it.
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"}, {"id":"v","type":"int64"} ] },
              { "id": "v", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "project", "input": "t", "columns": ["v"] } ] }
            ] }"""));
    }

    @Test
    void rejectsAKeyThatDoesNotMatchTheAggregateGroupBy() {
        // An aggregate re-keys by its group-by; a declared key that differs misrepresents row identity.
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["g"],
                "columns": [ {"id":"g","type":"string"}, {"id":"h","type":"string"},
                             {"id":"v","type":"int64"} ] },
              { "id": "v", "type": "virtual", "key": ["g", "h"],
                "pipeline": [ { "op": "aggregate", "input": "t", "groupBy": ["g"],
                  "aggregates": [ {"id":"sv","fn":"sum","of":"v"} ] } ] }
            ] }"""));
    }

    @Test
    void rejectsAKeyInADifferentOrderThanTheGroupBy() {
        // The RecordKey is built from the key values in order, so a re-ordered key is a different identity.
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["account", "symbol"],
                "columns": [ {"id":"account","type":"string"}, {"id":"symbol","type":"string"},
                             {"id":"v","type":"int64"} ] },
              { "id": "v", "type": "virtual", "key": ["symbol", "account"],
                "pipeline": [ { "op": "aggregate", "input": "t", "groupBy": ["account", "symbol"],
                  "aggregates": [ {"id":"sv","fn":"sum","of":"v"} ] } ] }
            ] }"""));
    }

    @Test
    void rejectsAnAggregateIdCollidingWithAGroupByColumn() {
        // Output 'g' would become the count, misrepresenting the declared key column keyed by the group value.
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["g"],
                "columns": [ {"id":"g","type":"string"} ] },
              { "id": "v", "type": "virtual", "key": ["g"],
                "pipeline": [ { "op": "aggregate", "input": "t", "groupBy": ["g"],
                  "aggregates": [ {"id":"g","fn":"count"} ] } ] }
            ] }"""));
    }

    @Test
    void rejectsADeriveThatOverwritesAKeyColumn() {
        // A derive preserves the RecordKey but replaces the field, so overwriting the key column 'k' would
        // desync row identity from its key value.
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"}, {"id":"v","type":"int64"} ] },
              { "id": "v", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "derive", "input": "t",
                  "columns": [ {"id":"k","type":"string","expr":"'x'"} ] } ] }
            ] }"""));
    }

    @Test
    void rejectsAJoinSelectThatReintroducesAKeyColumn() {
        // A project drops the key column 'k'; a join then re-adds 'k' from the right table. The RecordKey
        // is still the source's, so the field would carry a right value under the key's name — rejected.
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"}, {"id":"v","type":"int64"} ] },
              { "id": "r", "type": "source", "source": "s", "key": ["rk"],
                "columns": [ {"id":"rk","type":"int64"}, {"id":"k","type":"string"} ] },
              { "id": "vt", "type": "virtual", "key": ["k"],
                "pipeline": [
                  { "op": "project", "input": "t", "columns": ["v"] },
                  { "op": "join", "right": "r", "on": {"v":"rk"}, "select": {"k":"k"} } ] }
            ] }"""));
    }

    @Test
    void rejectsDuplicateDerivedColumnIds() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"} ] },
              { "id": "v", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "derive", "input": "t",
                  "columns": [ {"id":"x","type":"int64","expr":"1"},
                               {"id":"x","type":"string","expr":"null"} ] } ] }
            ] }"""));
    }

    @Test
    void rejectsAnEmptyKey() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"} ] },
              { "id": "v", "type": "virtual", "key": [],
                "pipeline": [ { "op": "filter", "input": "t", "expr": "true" } ] }
            ] }"""));
    }

    @Test
    void rejectsAnUnsupportedDerivedColumnType() {
        // An unknown/unsupported derive carrier must be rejected, not defaulted to bytes (which a constant
        // `null` expression would then let into the output schema).
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "t", "type": "source", "source": "s", "key": ["k"],
                "columns": [ {"id":"k","type":"string"} ] },
              { "id": "v", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "derive", "input": "t",
                  "columns": [ {"id":"x","type":"money","expr":"null"} ] } ] }
            ] }"""));
    }

    @Test
    void rejectsACycleAmongVirtualTables() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
            { "tables": [
              { "id": "a", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "b", "expr": "true" } ] },
              { "id": "b", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "a", "expr": "true" } ] }
            ] }"""));
    }
}
