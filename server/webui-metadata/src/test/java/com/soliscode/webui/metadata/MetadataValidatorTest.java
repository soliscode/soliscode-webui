/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Application Definition validator (doc 07 / M3 task 12 AC): a valid definition passes; an
 * invalid-definition corpus is each rejected with a precise, expected error.
 */
class MetadataValidatorTest {

    /**
     * The placeholder "view that needs nothing" since #273 withdrew {@code custom}: a table view over a
     * one-column fixture table, which every type-agnostic test (layout, ids, menus, actions) can carry.
     */
    private static final String FIXTURE_TABLE =
            " \"dataSources\": [ { \"id\": \"fixture.src\", \"plugin\": \"p\", \"adapterGroup\": \"g\" } ],"
            + " \"tables\": [ { \"id\": \"fixture.t\", \"type\": \"source\", \"source\": \"fixture.src\","
            + " \"columns\": [ { \"id\": \"k\", \"type\": \"string\" } ] } ],";
    private static final String FIXTURE_VIEW = "{ \"view\": { \"type\": \"table\", \"table\": \"fixture.t\" } }";

    /** A complete, valid definition: sources, source + virtual tables, a single-view panel, a
     *  multi-view (split) panel, a command, and a menu. */
    private static final String VALID =
            """
            {
              "metadataVersion": "1.0",
              "app": { "id": "market-app", "version": "1.4.0", "requiredRoles": ["trader", "viewer"] },
              "dataSources": [
                { "id": "src.marketdata", "plugin": "soliscode.kafka-consumer" },
                { "id": "src.oms", "plugin": "soliscode.rest", "adapterGroup": "oms-adapters" }
              ],
              "tables": [
                { "id": "table.quotes", "type": "source", "source": "src.marketdata", "key": ["symbol"],
                  "columns": [
                    { "id": "symbol", "type": "string" },
                    { "id": "bid", "type": "decimal" },
                    { "id": "ask", "type": "decimal" }
                  ], "requiredRoles": ["viewer"] },
                { "id": "table.summary", "type": "virtual", "key": ["symbol"],
                  "pipeline": [
                    { "op": "filter", "input": "table.quotes", "expr": "bid != 0" },
                    { "op": "derive", "columns": [ { "id": "mid", "type": "decimal", "expr": "(bid+ask)/2" } ] }
                  ], "requiredRoles": ["trader"] }
              ],
              "panels": [
                { "id": "panel.watchlist", "title": "Watchlist", "requiredRoles": ["viewer"],
                  "view": { "type": "table", "table": "table.quotes" } },
                { "id": "panel.trade", "title": "Trade", "layout": {
                  "direction": "column", "children": [
                    { "size": 2, "view": { "id": "quotes", "type": "table", "table": "table.quotes" } },
                    { "size": 1, "view": { "id": "order", "type": "form", "command": "cmd.submit-order" } }
                  ] } }
              ],
              "commands": [
                { "id": "cmd.submit-order", "title": "Submit Order", "source": "src.oms", "timeoutMs": 5000,
                  "unknownOutcomeGuidance": "Check the blotter before resubmitting.",
                  "requiredRoles": ["trader"],
                  "params": [
                    { "id": "symbol", "type": "string", "required": true },
                    { "id": "qty", "type": "int64", "required": true }
                  ] }
              ],
              "settings": [
                { "id": "grid.flashDurationMs", "title": "Flash", "type": "integer",
                  "default": 250, "minimum": 0, "maximum": 2000, "scopes": ["global", "app"] },
                { "id": "notifications.sound", "title": "Sound", "type": "boolean",
                  "default": true, "scopes": ["global"] }
              ],
              "menus": [
                { "id": "menu.market", "title": "Market", "items": [
                  { "type": "open-panel", "panel": "panel.watchlist" },
                  { "type": "separator" },
                  { "type": "builtin", "action": "settings" }
                ] }
              ]
            }
            """;

    private final MetadataValidator validator = new MetadataValidator();

    @Test
    void aWellFormedDefinitionPasses() {
        assertTrue(validator.validate(VALID).isEmpty(),
                () -> "expected no errors but got " + validator.validate(VALID));
    }

    @Test
    void aTopLevelSettingsBlockIsAccepted() {
        // doc 07 top-level settings[] (issue #54): the server serves the declarations opaquely (the client
        // interprets + validates them), so the validator must not reject a definition that carries them.
        final String withSettings =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "settings": [
                    { "id": "x.y", "title": "X", "type": "boolean", "default": false, "scopes": ["global"] }
                  ] }
                """;
        assertTrue(validator.validate(withSettings).isEmpty(),
                () -> "expected settings[] to be accepted but got " + validator.validate(withSettings));
    }

    @Test
    void malformedJsonIsRejected() {
        assertRejected("{ not json", "not valid JSON");
    }

    @Test
    void aBadIdFormatIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "market app!", "version": "1.0.0" } }
                """,
                "not a valid namespaced identifier");
    }

    @Test
    void aDuplicateIdIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" },
                    { "id": "dup", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "dup", "title": "T", "view": { "type": "table", "table": "fixture.t" } } ] }
                """,
                "duplicate id: dup");
    }

    @Test
    void aTableViewReferencingAnUnknownTableIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "nope" } } ] }
                """,
                "unknown table: nope");
    }

    @Test
    void aViewInsideALayoutReferencingAnUnknownTableIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "panels": [ { "id": "p", "title": "T", "layout": { "children": [
                    { "view": { "id": "g", "type": "table", "table": "nope" } } ] } } ] }
                """,
                "unknown table: nope");
    }

    @Test
    void aPanelWithNeitherViewNorLayoutIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "panels": [ { "id": "p", "title": "T" } ] }
                """,
                "requires a 'view' or a 'layout'");
    }

    @Test
    void aPanelDeclaringBothViewAndLayoutIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T",
                    "view": { "type": "table", "table": "fixture.t" },
                    "layout": { "children": [ { "view": { "type": "table", "table": "fixture.t" } } ] } } ] }
                """,
                "exactly one of 'view' or 'layout'");
    }

    @Test
    void duplicateViewIdsWithinAPanelAreRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": { "children": [
                    { "view": { "id": "dup", "type": "table", "table": "fixture.t" } },
                    { "view": { "id": "dup", "type": "table", "table": "fixture.t" } } ] } } ] }
                """,
                "duplicate view id within panel: dup");
    }

    // ── #72: a non-string / invalid view id is a server-accept/client-break divergence ──────────────

    @Test
    void aNonStringViewIdIsRejected() {
        // `id: 123` publishes today (Jackson coerces it to "123") but the client's str() defaults it to a
        // positional id — so it can silently collide with another view. Reject it at publish.
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": { "children": [
                    { "view": { "id": 123, "type": "table", "table": "fixture.t" } },
                    { "view": { "id": "view0", "type": "table", "table": "fixture.t" } } ] } } ] }
                """,
                "view id must be a string");
    }

    @Test
    void aViewIdWithInvalidCharactersIsRejected() {
        // A '/' would break the `<panelId>/<viewId>` key the client derives by string slicing.
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T",
                    "view": { "id": "a/b", "type": "table", "table": "fixture.t" } } ] }
                """,
                "view id is not a valid namespaced identifier");
    }

    @Test
    void anExplicitIdCollidingWithAPositionalDefaultIsStillRejected() {
        // The pre-existing uniqueness pass covers this (both sides compute the same positional default):
        // an explicit "view0" plus a defaulted (missing-id) leaf both resolve to view0.
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": { "children": [
                    { "view": { "id": "view0", "type": "table", "table": "fixture.t" } },
                    { "view": { "type": "table", "table": "fixture.t" } } ] } } ] }
                """,
                "duplicate view id within panel: view0");
    }

    @Test
    void anExplicitEmptyViewIdIsTreatedAsOmitted() {
        // "" is treated as omitted (positional), matching the client — accepted when it doesn't collide.
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": { "children": [
                    { "view": { "id": "", "type": "table", "table": "fixture.t" } },
                    { "view": { "id": "", "type": "table", "table": "fixture.t" } } ] } } ] }
                """);
    }

    // ── #73: split-tree bounds + direction / size ───────────────────────────────────────────────────

    @Test
    void anInvalidSplitDirectionIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": {
                    "direction": "horizontal", "children": [
                    { "view": { "type": "table", "table": "fixture.t" } } ] } } ] }
                """,
                "split direction must be 'row' or 'column'");
    }

    @Test
    void bothValidDirectionsAreAccepted() {
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": {
                    "direction": "row", "children": [
                    { "size": 2, "view": { "type": "table", "table": "fixture.t" } },
                    { "size": 1, "children": [ { "view": { "type": "table", "table": "fixture.t" } } ],
                      "direction": "column" }
                    ] } } ] }
                """);
    }

    @Test
    void aNonPositiveChildSizeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": { "children": [
                    { "size": 0, "view": { "type": "table", "table": "fixture.t" } } ] } } ] }
                """,
                "child size must be a positive number");
    }

    @Test
    void aNonNumericChildSizeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": { "children": [
                    { "size": "3", "view": { "type": "table", "table": "fixture.t" } } ] } } ] }
                """,
                "child size must be a positive number");
    }

    @Test
    void nullDirectionAndSizeAreTreatedAsOmitted() {
        // A null scalar is "no value", which the client defaults (direction → column, size → 1) — same as
        // omission — so only a meaningful-but-wrong value is rejected, matching how a null view id is
        // treated as omitted. Accepted, not rejected.
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "layout": {
                    "direction": null, "children": [
                    { "size": null, "view": { "type": "table", "table": "fixture.t" } } ] } } ] }
                """);
    }

    @Test
    void aLayoutNestedTooDeeplyIsRejected() {
        assertRejected(nestedLayout(40), "nested too deeply");
    }

    @Test
    void aLayoutAtTheDepthBoundIsAccepted() {
        assertValid(nestedLayout(30)); // < the 32 cap, comfortably
    }

    @Test
    void aLayoutWithTooManyNodesIsRejected() {
        final StringBuilder children = new StringBuilder();
        for (int i = 0; i < 300; i++) { // > the 256-node cap, all as siblings (fanout, not depth)
            children.append(i == 0 ? "" : ",").append(FIXTURE_VIEW);
        }
        assertRejected(
                "{ \"metadataVersion\": \"1.0\", \"app\": { \"id\": \"a\", \"version\": \"1\" }," + FIXTURE_TABLE
                        + " \"panels\": [ { \"id\": \"p\", \"title\": \"T\", \"layout\": { \"children\": ["
                        + children + "] } } ] }",
                "too many nodes");
    }

    /** A panel whose layout is {@code depth} nested single-child splits ending in a table view leaf. */
    private static String nestedLayout(final int depth) {
        final StringBuilder open = new StringBuilder();
        final StringBuilder close = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            open.append("{ \"children\": [ ");
            close.append(" ] }");
        }
        return "{ \"metadataVersion\": \"1.0\", \"app\": { \"id\": \"a\", \"version\": \"1\" }," + FIXTURE_TABLE
                + " \"panels\": [ { \"id\": \"p\", \"title\": \"T\", \"layout\": "
                + open + FIXTURE_VIEW + close + " } ] }";
    }

    /** A chart-view definition over a valid table `t` (columns ts/px), with the given `config` body. */
    private static String chartDef(final String config) {
        return """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s",
                    "columns": [ { "id": "ts", "type": "timestamp" }, { "id": "px", "type": "decimal" } ] } ],
                  "panels": [ { "id": "p", "title": "C", "view": { "type": "chart", "table": "t",
                    "config": { %s } } } ] }
                """.formatted(config);
    }

    @Test
    void aWellFormedLineChartPasses() {
        final String json = chartDef(
                "\"chartType\": \"line\", \"xAxis\": { \"column\": \"ts\", \"type\": \"time\" }, "
                        + "\"series\": [ { \"id\": \"s.px\", \"column\": \"px\" } ]");
        assertTrue(validator.validate(json).isEmpty(), () -> "expected no errors but got " + validator.validate(json));
    }

    @Test
    void aCandlestickChartIsRefusedWithAPointerToTheFinancePack() {
        // Candlestick moved to the finance pack (ADR-0045 D9, #274): refused at every version, naming
        // the new type, never "unknown chart type" (which would leave the author guessing).
        final String json = chartDef(
                "\"chartType\": \"candlestick\", \"xAxis\": { \"column\": \"ts\", \"type\": \"time\" }, "
                        + "\"series\": [ { \"id\": \"s\", \"column\": \"px\" } ]");
        assertRejected(json, "chartType 'candlestick' moved to the finance pack: use type finance.candlestick");
        assertTrue(validator.validate(json).stream().noneMatch(e -> e.message().contains("unknown chart type")),
                () -> String.valueOf(validator.validate(json)));
    }

    @Test
    void anUnknownChartTypeIsRejected() {
        // A SYNTHETIC type, never a roadmap one — a later slice implementing it would invert this
        // assertion silently (the #124 fixture trap: 'pie' sat here until pie became a real type).
        assertRejected(chartDef("\"chartType\": \"not-a-chart\", \"xAxis\": { \"column\": \"ts\" }, "
                + "\"series\": [ { \"id\": \"s\", \"column\": \"px\" } ]"), "unknown chart type: not-a-chart");
    }

    @Test
    void aBadLegendPositionIsRejectedAndTheEnumAccepted() {
        // A typo must fail publish rather than silently becoming the client default (T13, #117).
        assertRejected(chartDef("\"chartType\": \"line\", \"legendPosition\": \"left\", "
                + "\"xAxis\": { \"column\": \"ts\", \"type\": \"time\" }, "
                + "\"series\": [ { \"id\": \"s\", \"column\": \"px\" } ]"),
                "legendPosition must be 'top' or 'bottom': left");
        final String json = chartDef("\"chartType\": \"line\", \"legendPosition\": \"top\", "
                + "\"xAxis\": { \"column\": \"ts\", \"type\": \"time\" }, "
                + "\"series\": [ { \"id\": \"s\", \"column\": \"px\" } ]");
        assertTrue(validator.validate(json).isEmpty(), () -> "expected no errors but got " + validator.validate(json));
    }

    @Test
    void aChartWithoutAnXAxisColumnIsRejected() {
        assertRejected(chartDef("\"chartType\": \"line\", "
                + "\"series\": [ { \"id\": \"s\", \"column\": \"px\" } ]"), "a chart requires an 'xAxis.column'");
    }

    @Test
    void aChartWithoutSeriesIsRejected() {
        assertRejected(chartDef("\"chartType\": \"line\", \"xAxis\": { \"column\": \"ts\" }, \"series\": [ ]"),
                "a chart requires at least one series");
    }

    @Test
    void aChartSeriesWithoutAColumnIsRejected() {
        assertRejected(chartDef("\"chartType\": \"line\", \"xAxis\": { \"column\": \"ts\" }, "
                + "\"series\": [ { \"id\": \"s\" } ]"), "a chart series requires a 'column'");
    }

    @Test
    void theOldCandlestickSeriesBindingsAreRefusedWithThePointer() {
        // A line series still carrying ohlc/volume: the client ignores both, so publish says where they went.
        final String json = chartDef("\"chartType\": \"line\", \"xAxis\": { \"column\": \"ts\" }, "
                + "\"series\": [ { \"id\": \"s\", \"column\": \"px\", \"volume\": \"px\", "
                + "\"ohlc\": { \"open\": \"px\", \"high\": \"px\", \"low\": \"px\", \"close\": \"px\" } } ]");
        assertRejected(json, "'ohlc' is a candlestick binding; candlestick moved to the finance pack");
        assertRejected(json, "'volume' is a candlestick binding; candlestick moved to the finance pack");
    }

    @Test
    void aChartViewWithoutATableIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "panels": [ { "id": "p", "title": "C", "view": { "type": "chart",
                    "config": { "chartType": "line", "xAxis": { "column": "ts" },
                      "series": [ { "id": "s", "column": "px" } ] } } } ] }
                """,
                "a chart view requires a 'table'");
    }

    @Test
    void aChartViewWithAnUnknownTableIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "panels": [ { "id": "p", "title": "C", "view": { "type": "chart", "table": "nope",
                    "config": { "chartType": "line", "xAxis": { "column": "ts" },
                      "series": [ { "id": "s", "column": "px" } ] } } } ] }
                """,
                "unknown table: nope");
    }

    @Test
    void aChartWithNonArraySeriesIsRejected() {
        assertRejected(chartDef("\"chartType\": \"line\", \"xAxis\": { \"column\": \"ts\" }, \"series\": \"oops\""),
                "a chart requires at least one series");
    }

    @Test
    void aSourceTableWithAnUnknownDataSourceIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "t", "type": "source", "source": "nope",
                    "columns": [ { "id": "c", "type": "string" } ] } ] }
                """,
                "unknown data source: nope");
    }

    @Test
    void anUnknownColumnTypeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s",
                    "columns": [ { "id": "c", "type": "money" } ] } ] }
                """,
                "unknown column type: money");
    }

    @Test
    void customAndEditorAreRefusedBecauseNoClientRendersThem() {
        // ADR-0045 D2 (#273): both used to publish clean and render "not yet supported". A non-core panel
        // is a pack-qualified type now; `custom` returns with Phase 3 hot loading.
        for (final String type : new String[] {"custom", "editor"}) {
            assertRejected("""
                    { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                      "panels": [ { "id": "p", "title": "T", "view": { "type": "%s" } } ] }
                    """.formatted(type), "unknown view type: " + type);
        }
    }

    @Test
    void anUnknownViewTypeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "grid" } } ] }
                """,
                "unknown view type: grid");
    }

    @Test
    void aCommandWithoutFailoverGuidanceIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "commands": [ { "id": "c", "title": "C", "source": "s", "timeoutMs": 1000 } ] }
                """,
                "requires 'unknownOutcomeGuidance'");
    }

    @Test
    void aMenuOpeningAnUnknownPanelIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "menus": [ { "id": "m", "items": [ { "type": "open-panel", "panel": "nope" } ] } ] }
                """,
                "unknown panel: nope");
    }

    @Test
    void aCycleInVirtualTablesIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [
                    { "id": "t.a", "type": "virtual", "pipeline": [ { "op": "filter", "input": "t.b" } ] },
                    { "id": "t.b", "type": "virtual", "pipeline": [ { "op": "filter", "input": "t.a" } ] }
                  ] }
                """,
                "cycle in virtual table dependencies");
    }

    @Test
    void aCommandReferencingAnUnknownSourceIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "commands": [ { "id": "c", "title": "C", "source": "nope", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "x" } ] }
                """,
                "unknown data source: nope");
    }

    @Test
    void aNonStringIdIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": true, "title": "T", "view": { "type": "table", "table": "fixture.t" } } ] }
                """,
                "id must be a string");
    }

    @Test
    void aWellFormedLinkingBlockPasses() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "contextTypes": [ { "type": "org.soliscode.account", "fields": { "id": "string" } } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": {
                      "emits": [ { "trigger": "selection", "type": "fdc3.instrument",
                        "fields": { "id.ticker": "sym" } } ],
                      "consumes": [ { "type": "org.soliscode.account", "reaction": "filter",
                        "fields": { "sym": "id" } } ]
                    } } } ] }
                """;
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected no errors but got " + validator.validate(json));
    }

    @Test
    void aLinkingEmitReferencingAnUnknownColumnIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "emits": [ { "type": "fdc3.instrument",
                      "fields": { "id.ticker": "nope" } } ] } } } ] }
                """,
                "column 'nope' not found on table 't'");
    }

    @Test
    void aLinkingConsumeWithAnUnknownReactionIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "bogus",
                      "fields": { "sym": "id.ticker" } } ] } } } ] }
                """,
                "reaction must be one of");
    }

    @Test
    void aLinkingEmitWithAnEmptyColumnMappingIsRejected() {
        // The client's lenient parse drops an empty-value field entry; the server must reject it so a
        // server-valid document is never silently altered at runtime.
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "emits": [ { "type": "fdc3.instrument",
                      "fields": { "id.ticker": "" } } ] } } } ] }
                """,
                "must be a non-empty string");
    }

    @Test
    void aLinkingConsumeWithAnEmptyContextPathMappingIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "filter",
                      "fields": { "sym": "" } } ] } } } ] }
                """,
                "must be a non-empty string");
    }

    @Test
    void aLinkingEmitWithAnEmptyContextPathKeyIsRejected() {
        // #76: an emit key "" is a context path fed to setPath, which no-ops it — the sibling of the
        // empty-value bug. The server must reject it so the broadcast context isn't silently short a field.
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "emits": [ { "type": "fdc3.instrument",
                      "fields": { "": "sym" } } ] } } } ] }
                """,
                "context-path key must have a non-empty segment");
    }

    @Test
    void aLinkingEmitWithADotOnlyContextPathKeyIsRejected() {
        // "." / ".." split to only empty segments — the same setPath no-op as "".
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "emits": [ { "type": "fdc3.instrument",
                      "fields": { "..": "sym" } } ] } } } ] }
                """,
                "context-path key must have a non-empty segment");
    }

    @Test
    void aLinkingConsumeWithAnEmptyColumnKeyIsRejectedEvenForAVirtualTable() {
        // For a virtual table (no static schema) the "column not found" check is skipped, so without the
        // explicit key check an empty consume column key would slip through (#76).
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [
                    { "id": "base", "type": "source", "source": "s", "key": ["sym"],
                      "columns": [ { "id": "sym", "type": "string" } ] },
                    { "id": "t", "type": "virtual", "pipeline": [
                      { "op": "filter", "input": "base", "predicate": "true" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "filter",
                      "fields": { "": "id.ticker" } } ] } } } ] }
                """,
                "consume column key must be a non-empty string");
    }

    @Test
    void aNonTableViewWithLinkingAgainstAnUnknownTableIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "commands": [ { "id": "cmd.x", "title": "X", "source": "fixture.src", "timeoutMs": 5000,
                      "unknownOutcomeGuidance": "Check first.", "params": [] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "form", "table": "nope",
                    "command": "cmd.x", "linking": { "emits": [ { "type": "fdc3.instrument",
                      "fields": { "id.ticker": "sym" } } ] } } } ] }
                """,
                "linking references unknown table: nope");
    }

    @Test
    void aLinkingRuleWithAnUndeclaredContextTypeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "t",
                    "linking": { "emits": [ { "type": "org.soliscode.unknown",
                      "fields": { "id.ticker": "sym" } } ] } } } ] }
                """,
                "unknown context type: org.soliscode.unknown");
    }

    // --- Actions + chrome (ADR-0019, Phase A, #65) ---

    @Test
    void wellFormedGlobalActionsAndChromeAreAccepted() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" },
                    { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "panel.blotter", "title": "Blotter", "intents": ["navigate"],
                    "view": { "type": "table", "table": "fixture.t" } } ],
                  "commands": [ { "id": "cmd.x", "title": "X", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g" } ],
                  "chrome": { "topbar": { "labelStyle": "icon" }, "menubar": { "labelStyle": "text" } },
                  "actions": [
                    { "name": "open-blotter", "label": "Blotter", "icon": "table",
                      "target": { "openPanel": "panel.blotter" } },
                    { "name": "app-settings", "label": "Settings", "target": { "builtin": "settings" } },
                    { "name": "run-x", "target": { "command": "cmd.x" } },
                    { "name": "go", "target": { "intent": "navigate" } }
                  ] }
                """;
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected no errors but got " + validator.validate(json));
    }

    @Test
    void anIntentTargetNoPanelHandlesIsRejected() {
        // A typo'd intent now fails publish instead of accept-then-silently-drop (#69).
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "go", "target": { "intent": "nope" } } ] }
                """,
                "unknown intent (no panel handles it): nope");
    }

    @Test
    void anIntentHandlerDeclaredInALaterPanelStillResolves() {
        // The intent registry is built in the first pass, so an action can reference a handler declared AFTER
        // it in document order (#69) without a false rejection.
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "actions": [ { "name": "go", "target": { "intent": "navigate" } } ],
                  "panels": [ { "id": "p", "title": "T", "intents": ["navigate"],
                    "view": { "type": "table", "table": "fixture.t" } } ] }
                """;
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected no errors but got " + validator.validate(json));
    }

    @Test
    void anIntentContextWithoutATypeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "intents": ["ViewChart"],
                    "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "c", "target": { "intent": "ViewChart",
                    "context": { "id": {} } } } ] }
                """,
                "context requires a non-empty string 'type'");
    }

    @Test
    void aListCommandParamRequiresAScalarItemsType() {
        // #67: a `list` param is valid with a scalar `items`; rejected with a missing/non-scalar/nested items.
        final String ok =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "commands": [ { "id": "c", "title": "C", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g",
                    "params": [ { "id": "ids", "type": "list", "items": "string" } ] } ] }
                """;
        assertTrue(validator.validate(ok).isEmpty(), () -> "expected no errors but got " + validator.validate(ok));
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "commands": [ { "id": "c", "title": "C", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g",
                    "params": [ { "id": "ids", "type": "list" } ] } ] }
                """,
                "a list param requires an 'items' scalar type");
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "commands": [ { "id": "c", "title": "C", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g",
                    "params": [ { "id": "ids", "type": "list", "items": "list" } ] } ] }
                """,
                "a list param requires an 'items' scalar type");
    }

    @Test
    void requiredRolesOnAnActionValidatesAsAnArrayOfStrings() {
        // #68: requiredRoles is a valid client-side hide hint on an action (the server entitlement-filters).
        final String ok =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "x", "requiredRoles": ["trader"],
                    "target": { "builtin": "settings" } } ] }
                """;
        assertTrue(validator.validate(ok).isEmpty(), () -> "expected no errors but got " + validator.validate(ok));
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "x", "requiredRoles": "trader",
                    "target": { "builtin": "settings" } } ] }
                """,
                "requiredRoles must be an array");
    }

    @Test
    void aMalformedPanelIntentsListIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "intents": "navigate",
                    "view": { "type": "table", "table": "fixture.t" } } ] }
                """,
                "intents must be an array");
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "intents": [""],
                    "view": { "type": "table", "table": "fixture.t" } } ] }
                """,
                "an intent name must be a non-empty string");
    }

    @Test
    void aPhaseBActionGuardIsAccepted() {
        // enabledWhen/visibleWhen/selection are Phase B — a Phase-A client drops them, but validation must
        // accept them so a forward-looking document publishes cleanly.
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "guarded", "target": { "openPanel": "p" },
                    "enabledWhen": "sel.size > 0", "selection": { "min": 1 } } ] }
                """;
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected the Phase B fields to be accepted but got " + validator.validate(json));
    }

    @Test
    void aDuplicateActionNameIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [
                    { "name": "dup", "target": { "openPanel": "p" } },
                    { "name": "dup", "target": { "openPanel": "p" } }
                  ] }
                """,
                "duplicate action name: dup");
    }

    @Test
    void anActionNameInTheReservedLegacyMenuNamespaceIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "legacy-menu:m:0", "target": { "openPanel": "p" } } ] }
                """,
                "reserved 'legacy-menu:' namespace");
    }

    @Test
    void anActionOpeningAnUnknownPanelIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "x", "target": { "openPanel": "nope" } } ] }
                """,
                "unknown panel: nope");
    }

    @Test
    void anUnsupportedBuiltinActionIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "x", "target": { "builtin": "frobnicate" } } ] }
                """,
                "unsupported builtin: frobnicate");
    }

    @Test
    void aMultiTargetActionIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "x", "target": { "openPanel": "p", "command": "cmd.y" } } ] }
                """,
                "exactly one of");
    }

    @Test
    void anActionCommandTargetToAnUnknownCommandIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "x", "target": { "command": "cmd.nope" } } ] }
                """,
                "unknown command: cmd.nope");
    }

    @Test
    void anActionMissingATargetIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "x", "label": "X" } ] }
                """,
                "requires a 'target'");
    }

    @Test
    void aNonStringActionNameIsRejected() {
        // The interpreter drops a non-string name; the server must reject it so publish == what renders.
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": true, "target": { "openPanel": "p" } } ] }
                """,
                "action requires a non-empty string 'name'");
    }

    @Test
    void anIntentTargetWithoutANameIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "actions": [ { "name": "x", "target": { "intent": null } } ] }
                """,
                "intent target requires a non-empty string value");
    }

    @Test
    void anInvalidChromeLabelStyleIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "chrome": { "topbar": { "labelStyle": "huge" } } }
                """,
                "labelStyle must be one of");
    }

    @Test
    void theViewToolbarChromeContainerIsValidated() {
        // view-toolbar is a framework container (ADR-0019 Phase B): a valid labelStyle passes, an invalid
        // one is rejected — same as topbar/menubar.
        assertTrue(
                validator
                        .validate(
                                """
                                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                                  "chrome": { "view-toolbar": { "labelStyle": "both" } } }
                                """)
                        .isEmpty(),
                "expected a valid view-toolbar labelStyle to pass");
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "chrome": { "view-toolbar": { "labelStyle": "huge" } } }
                """,
                "labelStyle must be one of");
    }

    @Test
    void anUnknownChromeContainerIsIgnored() {
        // Forward-compat: the framework owns the container set, so an unrecognized container (and its
        // otherwise-invalid labelStyle) is inert, not a validation error.
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "chrome": { "future-toolbar": { "labelStyle": "new-style" } } }
                """;
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected an unknown chrome container to be ignored but got " + validator.validate(json));
    }

    // --- Scoped actions + bind typing (ADR-0019 Phase B, B5b) ---

    /** A definition with a command + a panel/view/row action set, for the scoped-action cases. */
    private static String scoped(final String panelActions, final String viewActions,
            final String rowActions) {
        return """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["k"],
                    "columns": [ { "id": "k", "type": "string" } ] } ],
                  "commands": [ { "id": "cmd.x", "title": "X", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g",
                    "params": [ { "id": "symbol", "type": "string" }, { "id": "qty", "type": "int64" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "actions": [ %s ],
                    "view": { "type": "table", "table": "t", "actions": [ %s ],
                      "config": { "rowActions": [ %s ] } } } ] }
                """.formatted(panelActions, viewActions, rowActions);
    }

    @Test
    void wellFormedScopedActionsAreAccepted() {
        final String json = scoped(
                "{ \"name\": \"p1\", \"target\": { \"builtin\": \"settings\" } }",
                "{ \"name\": \"v1\", \"target\": { \"openPanel\": \"p\" } }",
                "{ \"name\": \"r1\", \"target\": { \"command\": \"cmd.x\","
                        + " \"bind\": { \"symbol\": \"row.k\", \"qty\": \"1\" } } }");
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected scoped actions to be accepted but got " + validator.validate(json));
    }

    @Test
    void aDuplicateActionNameWithinARowScopeIsRejected() {
        assertRejected(
                scoped("", "",
                        "{ \"name\": \"dup\", \"target\": { \"openPanel\": \"p\" } },"
                                + "{ \"name\": \"dup\", \"target\": { \"openPanel\": \"p\" } }"),
                "duplicate action name: dup");
    }

    @Test
    void aRowActionOpeningAnUnknownPanelIsRejected() {
        assertRejected(
                scoped("", "", "{ \"name\": \"r\", \"target\": { \"openPanel\": \"nope\" } }"),
                "unknown panel: nope");
    }

    @Test
    void aScopedActionCommandBindReferencingANonParamIsRejected() {
        assertRejected(
                scoped("", "",
                        "{ \"name\": \"r\", \"target\": { \"command\": \"cmd.x\","
                                + " \"bind\": { \"nope\": \"row.k\" } } }"),
                "bind param 'nope' is not a param of command cmd.x");
    }

    @Test
    void aCommandBindThatIsNotAnObjectIsRejected() {
        // The interpreter's commandTarget drops a command action whose `bind` is not a plain object, so a
        // published document must reject it too (drift parity).
        assertRejected(
                scoped("", "",
                        "{ \"name\": \"r\", \"target\": { \"command\": \"cmd.x\", \"bind\": [] } }"),
                "bind must be an object");
    }

    @Test
    void aCommandBindWithANonStringValueIsRejected() {
        assertRejected(
                scoped("", "",
                        "{ \"name\": \"r\", \"target\": { \"command\": \"cmd.x\","
                                + " \"bind\": { \"symbol\": 42 } } }"),
                "bind param 'symbol' must be an action-expression string");
    }

    @Test
    void aCommandBulkPerRowIsAccepted() {
        final String json = scoped("", "",
                "{ \"name\": \"r\", \"target\": { \"command\": \"cmd.x\", \"bulk\": \"per-row\","
                        + " \"bind\": { \"symbol\": \"row.k\" } } }");
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected bulk 'per-row' to be accepted but got " + validator.validate(json));
    }

    @Test
    void aCommandBulkArrayWithASelectionBoundListParamIsAccepted() {
        // `array` (#67 slice 3): ONE command whose `list` param is collected from the selection.
        final String json = """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "commands": [ { "id": "cmd.bulk", "title": "B", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g",
                    "params": [ { "id": "ids", "type": "list", "items": "string" } ] } ],
                  "actions": [ { "name": "bulk", "target": { "command": "cmd.bulk", "bulk": "array",
                    "bind": { "ids": "selection.keys" } } } ] }
                """;
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected array bulk with a bound list param to be accepted but got "
                        + validator.validate(json));
    }

    @Test
    void aCommandBulkArrayWithoutABoundListParamIsRejected() {
        // `array` collects a list param from the selection; with none bound the flag is decorative.
        assertRejected(
                scoped("", "",
                        "{ \"name\": \"r\", \"target\": { \"command\": \"cmd.x\", \"bulk\": \"array\","
                                + " \"bind\": { \"symbol\": \"row.k\" } } }"),
                "bulk 'array' requires the action to bind at least one 'list' param");
    }

    @Test
    void aCommandBulkArrayWithSubmitModeIsAcceptedFromSlice4() {
        // It USED to be rejected, because `array` ran only in form mode on the client and a submit-mode
        // array would have published yet been dropped. ADR-0029 slice 4 runs submit mode, so the
        // restriction went with the deferral that created it — the rule was never about `array`.
        final String json = """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "commands": [ { "id": "cmd.bulk", "title": "B", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g",
                    "params": [ { "id": "ids", "type": "list", "items": "string" } ] } ],
                  "actions": [ { "name": "bulk", "target": { "command": "cmd.bulk", "bulk": "array",
                    "mode": "submit", "bind": { "ids": "selection.keys" } } } ] }
                """;
        assertValid(json);
    }

    @Test
    void aCommandBulkUnknownModeIsRejected() {
        assertRejected(
                scoped("", "",
                        "{ \"name\": \"r\", \"target\": { \"command\": \"cmd.x\", \"bulk\": \"nope\" } }"),
                "bulk mode must be 'per-row' or 'array'");
    }

    @Test
    void aSameActionNameAcrossDifferentScopesIsAllowed() {
        // Each scope is an independent namespace (the client resolves nearest-scope-wins), so a panel and a
        // row action may share a name.
        final String json = scoped(
                "{ \"name\": \"act\", \"target\": { \"builtin\": \"settings\" } }", "",
                "{ \"name\": \"act\", \"target\": { \"openPanel\": \"p\" } }");
        assertTrue(validator.validate(json).isEmpty(),
                () -> "expected same-name across scopes to be accepted but got " + validator.validate(json));
    }

    @Test
    void aNonPrimaryKeyColumnNamedKeyIsRejected() {
        // `key` is reserved for the row's primary key in action expressions (ADR-0019 B5b), so a column
        // named `key` would be shadowed — reject it at the table level.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["k"],
                    "columns": [ { "id": "k", "type": "string" }, { "id": "key", "type": "string" } ] } ] }
                """,
                "reserved for the row's primary key");
    }

    @Test
    void aColumnNamedKeyIsRejectedEvenAsTheSolePrimaryKey() {
        // `row.key` is always the primary key rendered as a string (RecordKey), so a same-named PK column
        // would still be shadowed (and its typed value coerced) — reject it regardless.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["key"],
                    "columns": [ { "id": "key", "type": "int64" } ] } ] }
                """,
                "reserved for the row's primary key");
    }

    @Test
    void aVirtualTableDeriveColumnNamedKeyIsRejected() {
        // The `key` reservation extends to virtual-table outputs — a derive column id here would emit a `key`
        // row field, shadowed by `row.key` just like a source column.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "v", "type": "virtual", "key": ["k"], "pipeline": [
                    { "op": "derive", "columns": [ { "id": "key", "type": "string", "expr": "'x'" } ] } ] } ] }
                """,
                "reserved for the row's primary key");
    }

    @Test
    void aVirtualTableJoinSelectOutputNamedKeyIsRejected() {
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "v", "type": "virtual", "key": ["k"], "pipeline": [
                    { "op": "join", "right": "other", "on": [], "select": { "key": "foo" } } ] } ] }
                """,
                "reserved for the row's primary key");
    }

    // ---- Indexed aggregate functions (#135) ---------------------------------------------------

    private static String aggregateDoc(final String version, final String aggregate) {
        return """
                { "metadataVersion": "%s", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "v", "type": "virtual", "key": ["k"], "pipeline": [
                    { "op": "aggregate", "groupBy": ["k"], "aggregates": [ %s ] } ] } ] }
                """.formatted(version, aggregate);
    }

    @Test
    void indexedAggregateFunctionsAreAcceptedFrom16() {
        for (final String fn : new String[] {"last", "min", "max"}) {
            assertTrue(validator.validate(aggregateDoc("1.6",
                            "{ \"id\": \"v\", \"fn\": \"" + fn + "\", \"of\": \"c\" }")).isEmpty(),
                    () -> "expected '" + fn + "' to publish at 1.6");
        }
    }

    @Test
    void indexedAggregateFunctionsAreFencedBelow16() {
        assertRejected(aggregateDoc("1.5", """
                { "id": "v", "fn": "last", "of": "c" }"""),
                "aggregate fn 'last' requires metadataVersion 1.6+");
    }

    @Test
    void anUnknownAggregateFnIsRejectedAtPUBLISH() {
        // Previously this only failed later, at pipeline reconcile (#135 moves the allow-list here).
        assertRejected(aggregateDoc("1.6", """
                { "id": "v", "fn": "median", "of": "c" }"""),
                "unknown aggregate fn: median");
    }

    @Test
    void byIsAcceptedOnlyWithLast() {
        assertTrue(validator.validate(aggregateDoc("1.6", """
                { "id": "v", "fn": "last", "of": "c", "by": "t" }""")).isEmpty(),
                "last takes an optional ordering column");
        for (final String fn : new String[] {"max", "sum"}) {
            assertRejected(aggregateDoc("1.6",
                            "{ \"id\": \"v\", \"fn\": \"" + fn + "\", \"of\": \"c\", \"by\": \"t\" }"),
                    "'by' is accepted only with the 'last' aggregate");
        }
    }

    @Test
    void theAdditiveFunctionsStillPublishAtAnyVersion() {
        assertTrue(validator.validate(aggregateDoc("1.0", """
                { "id": "v", "fn": "sum", "of": "c" }""")).isEmpty(),
                "the pre-existing functions are not fenced");
    }

    @Test
    void aVirtualTableAggregateOutputNamedKeyIsRejected() {
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "v", "type": "virtual", "key": ["k"], "pipeline": [
                    { "op": "aggregate", "groupBy": ["k"],
                      "aggregates": [ { "id": "key", "fn": "sum", "of": "x" } ] } ] } ] }
                """,
                "reserved for the row's primary key");
    }

    /**
     * `union` is a doc-06 operator the view engine implements ({@code UnionOperator}) and the
     * reconcile-time parser accepts — but the publish allow-list omitted it, so it was unreachable
     * through metadata (#138). The reconcile side was well covered; nothing checked that a document
     * which RECONCILES also PUBLISHES, which is the coherence
     * {@code VirtualTableGateCoherenceTest} now pins.
     */
    @Test
    void acceptsAUnionPipeline() {
        assertValid(unionDefinition("[\"eu\", \"us\"]"));
    }

    /**
     * A union names its inputs as an ARRAY, which the scalar `input`/`right` ref check never saw. An
     * unchecked typo published clean and failed at RECONCILE — a log warning and a missing table
     * instead of the publish error every other unknown table ref gets.
     */
    @Test
    void rejectsAUnionInputThatNamesAnUnknownTable() {
        assertRejected(unionDefinition("[\"eu\", \"nope\"]"), "unknown table: nope");
    }

    /**
     * Allow-listing `union` without teaching cycle detection about `inputs[]` would have let a cycle
     * carried through a union's ARRAY inputs publish clean — breaking the invariant this module
     * documents, for the one operator that does not name its refs with `input`.
     */
    @Test
    void rejectsACycleCarriedThroughAUnionsInputs() {
        assertRejected("""
            { "metadataVersion": "1.0",
              "app": { "id": "union-app", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
              "tables": [
                { "id": "eu", "type": "source", "source": "s", "key": ["id"],
                  "columns": [ {"id":"id","type":"string"} ] },
                { "id": "a", "type": "virtual", "key": ["id"],
                  "pipeline": [ { "op": "union", "inputs": ["eu", "b"] } ] },
                { "id": "b", "type": "virtual", "key": ["id"],
                  "pipeline": [ { "op": "filter", "input": "a", "expr": "true" } ] }
              ] }""", "cycle");
    }

    /**
     * `inputs` as an OBJECT: its `size()` is a field count, so indexing it positionally yields null.
     * The ref walk must not index it — a malformed shape is a shape error, not an NPE inside the
     * validator, which would escape as a 500 rather than a metadata error.
     */
    @Test
    void survivesAUnionWhoseInputsAreNotAnArray() {
        final List<MetadataError> errors = validator.validate("""
            { "metadataVersion": "1.0",
              "app": { "id": "union-app", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
              "tables": [
                { "id": "eu", "type": "source", "source": "s", "key": ["id"],
                  "columns": [ {"id":"id","type":"string"} ] },
                { "id": "u", "type": "virtual", "key": ["id"],
                  "pipeline": [ { "op": "union", "inputs": {"a": "eu", "b": "eu"} } ] }
              ] }""");
        assertNotNull(errors, "a malformed `inputs` must not throw out of the validator");
    }

    /** A two-source definition whose one virtual table unions {@code inputs}. */
    private static String unionDefinition(final String inputs) {
        return """
            { "metadataVersion": "1.0",
              "app": { "id": "union-app", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
              "tables": [
                { "id": "eu", "type": "source", "source": "s", "key": ["id"],
                  "columns": [ {"id":"id","type":"string"}, {"id":"px","type":"decimal"} ] },
                { "id": "us", "type": "source", "source": "s", "key": ["id"],
                  "columns": [ {"id":"id","type":"string"}, {"id":"px","type":"decimal"} ] },
                { "id": "all-quotes", "type": "virtual", "key": ["id"],
                  "pipeline": [ { "op": "union", "inputs": %s } ] }
              ] }""".formatted(inputs);
    }

    private void assertRejected(final String json, final String expected) {
        final List<MetadataError> errors = validator.validate(json);
        assertFalse(errors.isEmpty(), "expected validation errors");
        assertTrue(errors.stream().anyMatch(e -> e.message().contains(expected)),
                () -> "expected an error containing \"" + expected + "\" but got " + errors);
    }

    private void assertValid(final String json) {
        final List<MetadataError> errors = validator.validate(json);
        assertTrue(errors.isEmpty(), () -> "expected valid metadata but got " + errors);
    }

    @Test
    void rejectsAnOverlongIdSoEveryPublishableIdCanBeAudited() {
        // The id regex is unbounded, so without a length check an arbitrarily long app id publishes and
        // then fails downstream at audit_event.app_id VARCHAR(128) — losing the audit row instead of
        // rejecting the document (sweep finding #83).
        final String tooLong = "a".repeat(129);
        final List<MetadataError> errors = new MetadataValidator().validate("""
                { "metadataVersion": "1.0", "app": { "id": "%s", "version": "1" } }
                """.formatted(tooLong));
        assertTrue(errors.stream().anyMatch(e -> e.message().contains("exceeds 128 characters")),
                "an over-length app id must be rejected at publish: " + errors);
    }

    @Test
    void acceptsAnIdAtExactlyTheLengthBound() {
        final List<MetadataError> errors = new MetadataValidator().validate("""
                { "metadataVersion": "1.0", "app": { "id": "%s", "version": "1" } }
                """.formatted("a".repeat(128)));
        assertTrue(errors.isEmpty(), "128 characters is allowed (the column width): " + errors);
    }

    // ── #88: app-theme token-graph validation (cycles + unresolved refs) ─────────────────────────

    @Test
    void acceptsAValidAppThemeOverlay() {
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [ { "id": "theme.brand", "kind": "color", "mode": "light",
                    "tokens": { "semantic": { "--sc-color-primary": "#123456" },
                                "component": { "--sc-table-row-bg": "var(--sc-color-selected)" } } } ] }
                """);
    }

    @Test
    void rejectsAnAppThemeTokenReferenceCycle() {
        // A THROUGH-BASE cycle: bg-base points at the component token that (in the built-in base) aliases
        // back to bg-base. The client resolver throws on this — a boot crash for every user of the app.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [ { "id": "theme.cyclic", "kind": "color", "mode": "light",
                    "tokens": { "semantic": { "--sc-color-bg-base": "var(--sc-table-header-bg)" } } } ] }
                """, "cycle in theme token references");
    }

    @Test
    void rejectsAnAppThemeReferencingAnUnknownToken() {
        // The client tolerates a dangling ref (renders ''), but doc 07 requires references to resolve, so
        // the publish check rejects it — the intentional runtime-tolerates / publish-rejects split.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [ { "id": "theme.dangling", "kind": "color", "mode": "light",
                    "tokens": { "semantic": { "--sc-color-primary": "var(--sc-ref-brand-600)" } } } ] }
                """, "unknown token: --sc-ref-brand-600");
    }

    @Test
    void rejectsANonObjectThemeEntry() {
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" }, "themes": [ 42 ] }
                """, "theme must be an object");
    }

    @Test
    void acceptsAValidDensityAColorWithNoOverlayRefSeriesRampsAndNonStringValues() {
        // A valid density theme; a color theme may omit `tokens`; a non-string token value is dropped (the
        // base value stands); ref.series + ref.ramps overlay cleanly — none is a token-reference error.
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [
                    { "id": "density.tight", "kind": "density", "tokens": { "--sc-row-height": "20px" } },
                    { "id": "theme.bare", "kind": "color", "mode": "dark" },
                    { "id": "theme.series", "kind": "color", "mode": "light",
                      "tokens": { "ref": { "series": ["#111111", "#222222"],
                                           "ramps": { "--sc-ref-brand-500": "#333333" } },
                                  "semantic": { "--sc-color-primary": 123 } } } ] }
                """);
    }

    @Test
    void rejectsACyclicDensityToken() {
        // Density tokens are folded into the same flattened merged map, so a self-referential one crashes
        // the client at recompute just like a color cycle — the publish check must catch density too (#88).
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [ { "id": "density.cyclic", "kind": "density",
                    "tokens": { "--sc-row-height": "var(--sc-row-height)" } } ] }
                """, "cycle in theme token references");
    }

    @Test
    void rejectsACrossAxisColorDensityCycle() {
        // A color token and a density token that reference each other each RESOLVE against the default
        // partner (isolated-clean), but the pair cycles once selected together — the runtime flattens both
        // axes as one map. The cross-axis pass must reject it even though neither theme cycles alone (#88).
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [
                    { "id": "theme.cross", "kind": "color", "mode": "light",
                      "tokens": { "semantic": { "--sc-color-bg-base": "var(--sc-row-height)" } } },
                    { "id": "density.cross", "kind": "density",
                      "tokens": { "--sc-row-height": "var(--sc-color-bg-base)" } } ] }
                """, "across the color+density pair");
    }

    @Test
    void acceptsAOneWayCrossAxisReferenceThatDoesNotCloseALoop() {
        // A one-directional cross-axis ref is nonsensical but NOT a cycle — the pair check must not
        // over-report (a cycle needs the density to reference back).
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [
                    { "id": "theme.oneway", "kind": "color", "mode": "light",
                      "tokens": { "semantic": { "--sc-color-primary": "var(--sc-row-height)" } } },
                    { "id": "density.plain", "kind": "density", "tokens": { "--sc-row-height": "20px" } } ] }
                """);
    }

    @Test
    void rejectsAnAliasedOldKeyThatFormsAThroughBaseCycle() {
        // The client aliases pre-ADR-0020 keys at load, so `--sc-color-bg` becomes `--sc-color-bg-base` —
        // which, pointing at the component token that aliases back to bg-base, is a through-base cycle. The
        // server must alias too or it would MISS this (the raw key `--sc-color-bg` isn't in the base).
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "themes": [ { "id": "theme.aliascycle", "kind": "color", "mode": "light",
                    "tokens": { "semantic": { "--sc-color-bg": "var(--sc-table-header-bg)" } } } ] }
                """, "cycle in theme token references");
    }

    // --- ADR-0026 / #141: metadata-supplied asset URLs ------------------------------------------
    //
    // AssetRefVectorTest pins the RULE against the client; these pin that the validator actually
    // APPLIES it, at each of the five sites a metadata document can carry an asset URL. That split
    // matters: a rule with no call site is a green unit test over a feature nobody reaches.

    @Test
    void aHostileIconAssetOnAnActionIsRejected() {
        // actions[].icon is the case ADR-0019 introduced and the server checked NOWHERE before #141.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "intents": ["navigate"],
                    "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "go", "icon": { "asset": "https://evil.example/px.gif" },
                    "target": { "intent": "navigate" } } ] }
                """, "icon asset must be a same-origin relative path");
    }

    @Test
    void aHostileIconAssetOnAPanelIsRejected() {
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "icon": { "asset": "//evil.example/px.gif" },
                    "view": { "type": "table", "table": "fixture.t" } } ] }
                """, "icon asset must be a same-origin relative path");
    }

    @Test
    void aHostileIconAssetOnAMenuItemIsRejected() {
        // A menu item is lowered into an action client-side, icon and all, so it is the same sink.
        assertRejected("""
                { "metadataVersion": "1.1", "app": { "id": "a", "version": "1" },
                  "menus": [ { "id": "m", "items": [ { "type": "builtin", "action": "settings",
                    "icon": { "asset": "javascript:alert(1)" } } ] } ] }
                """, "icon asset must be a same-origin relative path");
    }

    @Test
    void aHostileSoundAssetIsRejected() {
        // sounds[] had NO server-side validation of any kind before #141 - not even shape.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "sounds": [ { "event": "notification.info", "default": "https://evil.example/a.mp3" } ] }
                """, "sound asset must be a same-origin relative path");
    }

    @Test
    void aHostileSoundRefSettingDefaultIsRejected() {
        // The path the design gate caught: a soundRef declaration's `default` is METADATA-supplied and
        // reaches new Audio() through SettingsService whenever no scope holds an override.
        assertRejected("""
                { "metadataVersion": "1.1", "app": { "id": "a", "version": "1" },
                  "settings": [ { "id": "app.ping", "title": "Ping", "type": "soundRef",
                    "default": "https://evil.example/a.mp3", "scopes": ["global"] } ] }
                """, "sound asset must be a same-origin relative path");
    }

    @Test
    void aSoundEntryMissingItsEventIsRejected() {
        // Shape mirrors the interpreter, which drops an entry with no event - so publishing one would
        // mean a document that validates and a sound that never plays.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "sounds": [ { "default": "sounds/ping.mp3" } ] }
                """, "sound requires a non-empty string 'event'");
    }

    @Test
    void relativeAssetRefsAtEverySitePublishCleanly() {
        // The other half of the gate: the rule must not cost legitimate metadata. If this ever fails,
        // the rule got stricter than the fixture says and authors are the ones who find out.
        assertValid("""
                { "metadataVersion": "1.1", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "intents": ["navigate"],
                    "icon": { "asset": "icons/panel.svg" }, "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "go", "icon": { "asset": "/icons/go.svg" },
                    "target": { "intent": "navigate" } } ],
                  "menus": [ { "id": "m", "items": [ { "type": "builtin", "action": "settings",
                    "icon": { "asset": "./icons/gear.svg" } } ] } ],
                  "settings": [ { "id": "app.ping", "title": "Ping", "type": "soundRef",
                    "default": "sounds/ping.mp3", "scopes": ["global"] } ],
                  "sounds": [ { "event": "notification.info", "default": "../sounds/info.mp3" } ] }
                """);
    }

    @Test
    void anIconStringTokenIsStillFine() {
        // Named registry tokens are the common case and are not asset URLs at all.
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p", "adapterGroup": "g" } ],
                  "panels": [ { "id": "p", "title": "T", "intents": ["navigate"],
                    "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "go", "icon": "table", "target": { "intent": "navigate" } } ] }
                """);
    }

    @Test
    void aHostileSoundRefDefaultIsRejectedAtEveryMetadataVersion() {
        // validateSettings() is otherwise gated on metadataVersion >= 1.1, but interpreter.ts reads
        // root['settings'] at EVERY version — so gating the asset check too would have left a
        // publishable bypass: declare the setting at 1.0 and the hostile default sails through.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "settings": [ { "id": "app.ping", "title": "Ping", "type": "soundRef",
                    "default": "https://evil.example/a.mp3", "scopes": ["global"] } ] }
                """, "sound asset must be a same-origin relative path");
    }

    @Test
    void theOtherSettingsRulesStayVersionGated() {
        // ...and the fix must not accidentally un-gate them: a reserved id namespace is a 1.1+ rule,
        // so a 1.0 document declaring one is still accepted.
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "settings": [ { "id": "theme.custom", "title": "T", "type": "string",
                    "scopes": ["global"] } ] }
                """);
    }

    // --- ADR-0027 / #145: an event class becomes a `sound.<event>` setting id -----------------------

    @Test
    void aLongDottedSoundEventIsCheckedWithoutOverflowingTheStack() {
        // The event has no length limit, so the identifier rule must not recurse per segment (#402).
        final List<String> errors = new ArrayList<>();
        final String event = "a" + ".a".repeat(200_000);

        AssetRef.checkSounds(JsonNodeFactory.instance.arrayNode().add(JsonNodeFactory.instance.objectNode()
                .put("event", event).put("default", "sounds/x.mp3")), (path, message) -> errors.add(path));
        assertEquals(List.of(), errors);

        AssetRef.checkSounds(JsonNodeFactory.instance.arrayNode().add(JsonNodeFactory.instance.objectNode()
                .put("event", event + "!").put("default", "sounds/x.mp3")), (path, message) -> errors.add(path));
        assertEquals(List.of("/sounds/0/event"), errors);
    }

    @Test
    void aSoundEventClassThatCouldNotBeASettingIdIsRejected() {
        // It was only ever a map key before; now the framework emits a setting from it, so a class
        // with a space would publish and then render an unusable control.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "sounds": [ { "event": "not a valid id", "default": "sounds/x.mp3" } ] }
                """, "sound event class must be a valid id");
    }

    @Test
    void aDuplicateSoundEventClassIsRejected() {
        // SoundMap is last-declaration-wins, so the same class declared twice - once locked, once
        // customizable - could emit a user control that silently does nothing.
        assertRejected("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "sounds": [ { "event": "notification.fill", "default": "sounds/a.mp3" },
                              { "event": "notification.fill", "default": "sounds/b.mp3",
                                "userCustomizable": false } ] }
                """, "duplicate sound event class: notification.fill");
    }

    @Test
    void anAppMayNotSquatTheReservedSoundNamespace() {
        assertRejected("""
                { "metadataVersion": "1.1", "app": { "id": "a", "version": "1" },
                  "settings": [ { "id": "sound.notification.fill", "title": "S", "type": "string",
                    "scopes": ["global"] } ] }
                """, "setting id namespace 'sound.*' is reserved");
    }

    @Test
    void ordinarySoundDeclarationsStillPublish() {
        // The other half of the gate: dotted event classes are the normal shape and must stay legal.
        assertValid("""
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "sounds": [ { "event": "notification.fill", "default": "sounds/fill.mp3" },
                              { "event": "notification.error", "default": "/sounds/err.mp3",
                                "userCustomizable": false } ] }
                """);
    }
}
