/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the shared charts vectors cannot say about the 1.30 chart rules (#280): the error COUNT and PATH,
 * and the malformed shapes no client expectation is worth pinning. The vectors check only that an
 * expected message is present.
 */
class ChartRulesTest {

    private static List<MetadataError> validate(final String config) {
        return validate("t", config);
    }

    /** The fixture document with its chart view bound to {@code table}, declared ({@code t}) or not. */
    private static List<MetadataError> validate(final String table, final String config) {
        return new MetadataValidator().validate("""
                { "metadataVersion": "1.30", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s1", "key": ["k"],
                    "columns": [ { "id": "k", "type": "string" }, { "id": "x", "type": "timestamp" },
                                 { "id": "a", "type": "float64" }, { "id": "b", "type": "int64" } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "chart", "table": "%s",
                    "config": %s } } ] }
                """.formatted(table, config));
    }

    /** Each error as {@code path: message}, so a test pins both and their order. */
    private static List<String> described(final List<MetadataError> errors) {
        return errors.stream().map(e -> e.path() + ": " + e.message()).toList();
    }

    private static void assertOnly(final List<MetadataError> errors, final String path, final String message) {
        assertEquals(1, errors.size(), () -> String.valueOf(errors));
        assertEquals(path, errors.get(0).path());
        assertTrue(errors.get(0).message().contains(message), () -> String.valueOf(errors));
    }

    @Test
    void aStackGroupSpanningBothAxesIsReportedOnceForTheGroup() {
        final List<MetadataError> errors = validate("""
                { "chartType": "area", "xAxis": { "column": "x" }, "series": [
                  { "id": "s1", "column": "a", "stack": "g" },
                  { "id": "s2", "column": "b", "stack": "g", "yAxis": "right" },
                  { "id": "s3", "column": "a", "stack": "g", "yAxis": "right" } ] }
                """);
        assertOnly(errors, "/panels/0/view/config/series/1/stack", "stack group 'g' spans both y axes");
    }

    @Test
    void twoGroupsOnDifferentAxesAreAccepted() {
        assertEquals(List.of(), validate("""
                { "chartType": "bar", "xAxis": { "column": "x" }, "series": [
                  { "id": "s1", "column": "a", "stack": "g" },
                  { "id": "s2", "column": "b", "stack": "h", "yAxis": "right" } ] }
                """));
    }

    @Test
    void yAxesThatIsNotAnObjectIsRefused() {
        assertOnly(validate("""
                { "chartType": "line", "xAxis": { "column": "x" }, "series": [ { "id": "s", "column": "a" } ],
                  "yAxes": "left" }
                """), "/panels/0/view/config/yAxes", "'yAxes' must be an object");
    }

    @Test
    void aSideThatIsNotAnObjectIsRefused() {
        assertOnly(validate("""
                { "chartType": "line", "xAxis": { "column": "x" }, "series": [ { "id": "s", "column": "a" } ],
                  "yAxes": { "left": "Bytes" } }
                """), "/panels/0/view/config/yAxes/left", "'yAxes.left' must be an object");
    }

    @Test
    void aNullYAxesAndANullSideAreAbsent() {
        assertEquals(List.of(), validate("""
                { "chartType": "line", "xAxis": { "column": "x" },
                  "series": [ { "id": "s", "column": "a", "yAxis": null, "stack": null } ], "yAxes": null }
                """));
    }

    @Test
    void aNonStringSideIsRefused() {
        assertOnly(validate("""
                { "chartType": "line", "xAxis": { "column": "x" },
                  "series": [ { "id": "s", "column": "a", "yAxis": 1 } ] }
                """), "/panels/0/view/config/series/0/yAxis", "'yAxis' must be 'left' or 'right'");
    }

    @Test
    void aHistogramWithAStringMaxReportsTheMax() {
        assertOnly(validate("""
                { "chartType": "histogram", "histogram": { "column": "a", "min": 0, "max": "9" } }
                """), "/panels/0/view/config/histogram/max", "'max' must be a number");
    }

    @Test
    void aHistogramColumnOfEmptyTextIsMissing() {
        assertOnly(validate("""
                { "chartType": "histogram", "histogram": { "column": "" } }
                """), "/panels/0/view/config/histogram/column", "a histogram requires a 'column'");
    }

    @Test
    void aHistogramOverAnUnknownVirtualSchemaStillRefusesANonStringColumn() {
        final List<MetadataError> errors = new MetadataValidator().validate("""
                { "metadataVersion": "1.30", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s1", "key": ["k"],
                    "columns": [ { "id": "k", "type": "string" }, { "id": "a", "type": "float64" } ] },
                    { "id": "v", "type": "virtual", "key": ["k"], "pipeline": [ { "op": "aggregate", "input": "t",
                      "groupBy": ["k"], "aggregates": [ { "id": "s", "fn": "sum", "of": "a" } ] } ] } ],
                  "panels": [ { "id": "p", "title": "T", "view": { "type": "chart", "table": "v",
                    "config": { "chartType": "histogram", "histogram": { "column": 4 } } } } ] }
                """);
        assertOnly(errors, "/panels/0/view/config/histogram/column", "histogram binding must be a string column id");
    }

    @Test
    void aValidScatterWithEveryOptionIsAccepted() {
        assertEquals(List.of(), validate("""
                { "chartType": "scatter", "xAxis": { "column": "a", "type": "value" },
                  "series": [ { "id": "s", "column": "b", "yAxis": "right" } ],
                  "yAxes": { "left": { "name": "A" }, "right": { "name": "B" } },
                  "scatter": { "label": "k", "limit": 1000 }, "legendPosition": "top" }
                """));
    }

    @Test
    void aValidHistogramAtTheBoundsIsAccepted() {
        assertEquals(List.of(), validate("""
                { "chartType": "histogram", "histogram": { "column": "b", "bins": 100, "min": -1, "max": 1,
                  "limit": 1 }, "titlePosition": "top" }
                """));
    }

    @Test
    void everyForeignBlockIsRefusedOnceAtItsOwnPathAndTheOwnBlockIsNot() {
        final List<MetadataError> errors = validate("""
                { "chartType": "histogram", "histogram": { "column": "b" },
                  "gauge": { "keyValue": "k", "column": "a" }, "pie": { "category": "k", "value": "a" },
                  "scatter": { "limit": 10 }, "heatmap": { "x": "k", "y": "k", "value": "a" } }
                """);
        assertEquals(List.of("/panels/0/view/config/gauge", "/panels/0/view/config/pie",
                "/panels/0/view/config/scatter", "/panels/0/view/config/heatmap"),
                errors.stream().map(MetadataError::path).toList(), () -> String.valueOf(errors));
    }

    @Test
    void anUnknownChartTypeIsNotAlsoToldItsBlocksDoNotApply() {
        assertOnly(validate("""
                { "chartType": "radar", "xAxis": { "column": "x" }, "series": [ { "id": "s", "column": "a" } ],
                  "pie": { "category": "k", "value": "a" } }
                """), "/panels/0/view/config/chartType", "unknown chart type: radar");
    }

    @Test
    void everyCartesianAndHistoryKeyOnAPieOrGaugeIsRefusedOnceAtItsOwnPath() {
        final String refused = """
                "xAxis": { "column": "x" }, "series": [ { "id": "s", "column": "a" } ],
                "seriesKey": "k", "seriesCap": 4, "historyDepth": 50, "maxPoints": 200 }""";
        final List<String> paths = List.of("/panels/0/view/config/xAxis", "/panels/0/view/config/series",
                "/panels/0/view/config/seriesKey", "/panels/0/view/config/seriesCap",
                "/panels/0/view/config/historyDepth", "/panels/0/view/config/maxPoints");
        for (final String binding : List.of("""
                { "chartType": "pie", "pie": { "category": "k", "value": "a" },""", """
                { "chartType": "gauge", "gauge": { "keyValue": "k", "column": "a" },""")) {
            final List<MetadataError> errors = validate(binding + refused);
            assertEquals(paths, errors.stream().map(MetadataError::path).toList(), () -> String.valueOf(errors));
        }
    }

    @Test
    void aPieOrGaugeMissingItsBlockIsStillToldItsCartesianKeysDoNotApply() {
        for (final String chartType : List.of("pie", "gauge")) {
            final List<MetadataError> errors = validate("""
                    { "chartType": "%s", "xAxis": { "column": "x" }, "series": [ { "id": "s", "column": "a" } ] }
                    """.formatted(chartType));
            assertEquals(List.of("/panels/0/view/config/xAxis", "/panels/0/view/config/series",
                    "/panels/0/view/config/" + chartType), errors.stream().map(MetadataError::path).toList(),
                    () -> String.valueOf(errors));
        }
    }

    @Test
    void aGaugeReportsAnEmptyKeyValueAStringMaxAndAnUnknownColumnInOrder() {
        assertEquals(List.of(
                "/panels/0/view/config/gauge/keyValue: gauge requires a non-empty string 'keyValue'",
                "/panels/0/view/config/gauge: gauge min/max must be numbers",
                "/panels/0/view/config/gauge/column: unknown column: nope"),
                described(validate("""
                        { "chartType": "gauge", "gauge": { "keyValue": "", "column": "nope", "min": 0, "max": "9" } }
                        """)));
    }

    @Test
    void aGaugeOverAnUndeclaredTableIsToldOnlyThatTheTableIsUnknown() {
        // No key[] and no schema for an undeclared table: the key and column rules skip, not misfire.
        assertEquals(List.of("/panels/0/view/table: unknown table: nope"), described(validate("nope", """
                { "chartType": "gauge", "gauge": { "keyValue": "AAPL", "column": "a" } }
                """)));
    }

    @Test
    void aPieRefusesANonStringValueAndAnUnknownCategory() {
        assertEquals(List.of("/panels/0/view/config/pie/value: pie requires a string 'value'",
                "/panels/0/view/config/pie/category: unknown column: nope"), described(validate("""
                        { "chartType": "pie", "pie": { "category": "nope", "value": 3 } }
                        """)));
    }

    @Test
    void aPieRefusesANonStringCategoryWithoutLookingItUp() {
        assertEquals(List.of("/panels/0/view/config/pie/category: pie requires a non-empty string 'category'"),
                described(validate("""
                        { "chartType": "pie", "pie": { "category": 5, "value": "a" } }
                        """)));
    }

    @Test
    void rangesOnACategoryAxisAreRefused() {
        assertEquals(List.of("/panels/0/view/config/xAxis/ranges: xAxis.ranges is not supported on a 'category' axis"),
                described(validate("""
                        { "chartType": "bar", "xAxis": { "column": "b", "type": "category", "ranges": ["5m"] },
                          "series": [ { "id": "s", "column": "a" } ] }
                        """)));
    }

    @Test
    void aValueAxisRangeMustBeAPositiveFiniteNumberAndAnUnparsedDefaultIsReportedOnce() {
        // 1e400 parses to an infinite double. The default `range` is reported at its own path and then not
        // again as a non-member of `ranges`: a span that does not parse has no membership to check.
        assertEquals(List.of(
                "/panels/0/view/config/xAxis/ranges/0: a 'value' axis range must be a positive number: 0",
                "/panels/0/view/config/xAxis/ranges/1: a 'value' axis range must be a positive number: Infinity",
                "/panels/0/view/config/xAxis/range: a 'value' axis range must be a positive number: -1"),
                described(validate("""
                        { "chartType": "line", "xAxis": { "column": "a", "type": "value",
                          "ranges": [0, 1e400, 5], "range": -1 }, "series": [ { "id": "s", "column": "b" } ] }
                        """)));
    }

    @Test
    void aTimeAxisRangeMustBeADurationStringAndAnUnparsedDefaultIsReportedOnce() {
        assertEquals(List.of(
                "/panels/0/view/config/xAxis/ranges/0: a 'time' axis range must be a duration like '5m' "
                        + "(<positive integer><s|m|h|d>): 5",
                "/panels/0/view/config/xAxis/range: a 'time' axis range must be a duration like '5m' "
                        + "(<positive integer><s|m|h|d>): bad"),
                described(validate("""
                        { "chartType": "line", "xAxis": { "column": "x", "ranges": [5, "1m"], "range": "bad" },
                          "series": [ { "id": "s", "column": "a" } ] }
                        """)));
    }
}
