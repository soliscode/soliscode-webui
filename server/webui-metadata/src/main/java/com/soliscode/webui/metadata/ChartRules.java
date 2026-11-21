/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The publish rules of a {@code chart} view (features/charts.md and its per-type docs).
 *
 * <p>Every chart type's rules live here, beside {@link ChartColumns}, which holds the column-type sets
 * the bindings are checked against: the chart type list, the x-axis kind and range grammar (T21–T24),
 * {@code legendPosition} (T13) and {@code titlePosition} (T19), the gauge (T16) and pie (T18)
 * bindings, and from metadataVersion 1.30 (#280) the {@code scatter} (T28) and {@code histogram} (T29)
 * types, stacked series (T26) and a second y axis (T27); from 1.31 (#126) the {@code heatmap} (T31).
 *
 * <p>From 1.30 the rules follow doc 16 G2: an option a chart type does not honor is refused rather than
 * accepted and ignored, and each 1.30 key is refused below 1.30 (the {@code titlePosition} 1.5 and
 * {@code xAxis.range} 1.7 precedent for a new chart field). The series-level {@code stack} and
 * {@code yAxis} and the view-level {@code yAxes} are checked for EVERY chart type, before the gauge
 * and pie bindings return early, so a stack on a pie series is refused rather than skipped.
 *
 * <p>Each per-type binding block ({@code gauge}, {@code pie}, {@code scatter}, {@code histogram},
 * {@code heatmap}) is refused on every chart type but its own (#343). Below 1.30 a foreign {@code gauge}
 * or {@code pie} block stays accepted and ignored, as it was when those versions were current; the other
 * three are keys no pre-1.30 document had (scatter and histogram 1.30, heatmap 1.31), so they are refused
 * at every version. The same 1.30 fence holds for the cartesian ({@code xAxis}, {@code series}) and history
 * keys on a pie or gauge (#348), which the histogram and heatmap refuse at every version.
 */
final class ChartRules {

    /** The core chart types. No {@code candlestick}: it moved to the finance pack (ADR-0045 D9, #274). */
    static final Set<String> CHART_TYPES =
            Set.of("line", "area", "bar", "gauge", "pie", "scatter", "histogram", "heatmap");

    /** The x-axis kinds a cartesian chart may declare (features/charts.md T21, #137). */
    private static final Set<String> X_AXIS_TYPES = Set.of("time", "value", "category");
    /** Duration suffix → milliseconds, for comparing declared ranges by SPAN (T24). */
    private static final Map<Character, Long> RANGE_UNIT_MS =
            Map.of('s', 1_000L, 'm', 60_000L, 'h', 3_600_000L, 'd', 86_400_000L);
    /** A {@code time} axis range: a positive integer with a unit suffix (features/charts.md T22). */
    private static final Pattern RANGE_DURATION = Pattern.compile("^[1-9]\\d*[smhd]$");

    /** The chart types a series may stack on (T26). */
    private static final Set<String> STACKABLE = Set.of("line", "area", "bar");
    /** The chart types whose series sit on a value y axis, so may pick a side (T27). */
    private static final Set<String> TWO_AXES = Set.of("line", "area", "bar", "scatter");
    private static final Set<String> AXIS_SIDES = Set.of("left", "right");
    private static final Set<String> SCATTER_KEYS = Set.of("label", "limit");
    private static final Set<String> HISTOGRAM_KEYS = Set.of("column", "bins", "min", "max", "limit");
    private static final Set<String> HEATMAP_KEYS = Set.of("x", "y", "value", "min", "max", "limit");
    /** The cartesian binding a whole-option type (pie, gauge, histogram, heatmap) replaces with its own block. */
    private static final List<String> CARTESIAN_KEYS = List.of("xAxis", "series");
    /** History keys no chart but a line, area or bar has a use for (T30; pie and gauge from 1.30, #348). */
    private static final List<String> NO_HISTORY_KEYS = List.of("seriesKey", "seriesCap", "historyDepth", "maxPoints");
    /** Each chart type's own binding block, refused on every other type (doc 16 G2, #343). */
    private static final List<String> TYPE_BLOCKS = List.of("gauge", "pie", "scatter", "histogram", "heatmap");
    /** The blocks that predate 1.30, which a pre-1.30 document may still carry, ignored, on another type. */
    private static final Set<String> PRE_130_BLOCKS = Set.of("gauge", "pie");
    /** The largest row window a scatter or histogram may ask for (T30: the default viewport cap). */
    private static final int MAX_ROW_LIMIT = 1000;
    private static final int MAX_BINS = 100;
    private static final int MAX_PIE_LIMIT = 50;
    private static final double GAUGE_DEFAULT_MAX = 100;

    /** A table's chart-bindable columns (id → type), or null when its schema is not known. */
    @FunctionalInterface
    interface Columns {
        /**
         * The columns of {@code table}.
         *
         * @param table a table id
         * @return its columns (id → declared type), or null when they are not known at publish
         */
        @Nullable Map<String, String> of(String table);
    }

    /** A table's declared key columns, or null for an undeclared table. */
    @FunctionalInterface
    interface Keys {
        /**
         * The declared {@code key[]} of {@code table}.
         *
         * @param table a table id
         * @return its key columns, or null for an undeclared table
         */
        @Nullable List<String> of(String table);
    }

    private final String version;
    private final Set<String> tableIds;
    private final Columns columns;
    private final Keys keys;
    private final BiConsumer<String, String> err;

    ChartRules(final String metadataVersion, final Set<String> declaredTables, final Columns chartColumns,
            final Keys tableKeys, final BiConsumer<String, String> sink) {
        this.version = metadataVersion;
        this.tableIds = declaredTables;
        this.columns = chartColumns;
        this.keys = tableKeys;
        this.err = sink;
    }

    /**
     * A chart view: a bound table, a known chart type, the series options every type is checked for, and
     * then the type's own binding.
     *
     * @param view the view node
     * @param base the view's JSON pointer
     */
    void check(final JsonNode view, final String base) {
        final String table = view.path("table").asText("");
        if (table.isEmpty()) {
            err.accept(base + "/table", "a chart view requires a 'table'");
        } else if (!tableIds.contains(table)) {
            err.accept(base + "/table", "unknown table: " + table);
        }
        final JsonNode config = view.path("config");
        final String chartType = config.path("chartType").asText("");
        if (ChartColumns.CANDLESTICK.equals(chartType)) {
            err.accept(base + "/config/chartType", "chartType 'candlestick' " + ChartColumns.MOVED);
        } else if (!CHART_TYPES.contains(chartType)) {
            err.accept(base + "/config/chartType", "unknown chart type: " + chartType);
        }
        // Before the per-type returns below: a stack or a side on a pie or gauge series is refused, not skipped.
        checkSeriesOptions(config, chartType, base);
        validateLegendPosition(config, base);
        validateTitlePosition(config, base);
        refuseForeignBlocks(config, chartType, base);
        switch (chartType) {
            case "pie" -> {
                // The category→value snapshot binding (features/charts/pie.md T18, metadataVersion 1.4): pie
                // replaces xAxis/series like gauge. Link overlays are ALLOWED (the pie's subscription uses
                // sort + window, never the filter) — no consume rejection here.
                fence(base, chartType, 1, 4);
                validatePie(config, table, base);
            }
            case "gauge" -> {
                // The single-value binding (features/charts/gauge.md T16, metadataVersion 1.3): gauge
                // replaces xAxis/series — the cartesian requirements below do not apply.
                fence(base, chartType, 1, 3);
                validateGauge(view, config, table, base);
            }
            case "histogram" -> {
                fence(base, chartType, 1, 30);
                validateHistogram(config, table, base);
            }
            case "heatmap" -> {
                fence(base, chartType, 1, 31);
                validateHeatmap(config, table, base);
            }
            default -> validateCartesian(config, chartType, table, base);
        }
    }

    /** The cartesian requirements (line, area, bar, scatter, and an unknown type): an x and series. */
    private void validateCartesian(final JsonNode config, final String chartType, final String table,
            final String base) {
        if (config.path("xAxis").path("column").asText("").isEmpty()) {
            err.accept(base + "/config/xAxis", "a chart requires an 'xAxis.column'");
        }
        validateXAxisRange(config.path("xAxis"), base + "/config/xAxis");
        if ("scatter".equals(chartType)) {
            fence(base, chartType, 1, 30);
            validateScatter(config, table, base);
        }
        final JsonNode series = config.path("series");
        if (!series.isArray() || series.isEmpty()) {
            err.accept(base + "/config/series", "a chart requires at least one series");
            return;
        }
        for (int s = 0; s < series.size(); s++) {
            final JsonNode ser = series.get(s);
            final String sbase = base + "/config/series/" + s;
            final JsonNode id = ser.path("id");
            if (!id.isTextual() || id.asText().isBlank()) {
                err.accept(sbase + "/id", "required non-empty string is missing");
            }
            if (ser.path("column").asText("").isEmpty()) {
                err.accept(sbase, "a chart series requires a 'column'");
            }
            ChartColumns.refuseCandlestickBindings(ser, sbase, err);
        }
        ChartColumns.checkCartesian(config, base, columns.of(table), err);
    }

    /**
     * {@code chartType} requires {@code major.minor}: the gauge 1.3 / pie 1.4 / scatter and histogram 1.30 /
     * heatmap 1.31 fence.
     */
    private void fence(final String base, final String chartType, final int major, final int minor) {
        if (MetadataVersions.below(version, major, minor)) {
            err.accept(base + "/config/chartType",
                    "chartType '" + chartType + "' requires metadataVersion " + major + "." + minor + "+");
        }
    }

    private boolean below130() {
        return MetadataVersions.below(version, 1, 30);
    }

    private static boolean present(final JsonNode node) {
        return !node.isMissingNode() && !node.isNull();
    }

    /**
     * T26 {@code series[].stack} and T27 {@code series[].yAxis} / {@code yAxes}, for every chart type.
     * A stack group's members must share an axis: a sum of values in different units is not a total.
     */
    private void checkSeriesOptions(final JsonNode config, final String chartType, final String base) {
        final JsonNode series = config.path("series");
        final Map<String, String> groupSide = new HashMap<>();
        final Set<String> spanning = new HashSet<>();
        boolean anyRight = false;
        for (int s = 0; series.isArray() && s < series.size(); s++) {
            final JsonNode ser = series.get(s);
            final String sbase = base + "/config/series/" + s;
            final String stack = checkStack(ser.path("stack"), chartType, sbase);
            final String side = checkSide(ser.path("yAxis"), chartType, sbase);
            anyRight |= "right".equals(side);
            if (stack != null) {
                final String first = groupSide.putIfAbsent(stack, side);
                if (first != null && !first.equals(side) && spanning.add(stack)) {
                    err.accept(sbase + "/stack", "stack group '" + stack + "' spans both y axes");
                }
            }
        }
        checkYAxes(config.path("yAxes"), chartType, anyRight, base + "/config/yAxes");
    }

    /** The series' stack group when it is a valid one, else null (reporting why). */
    private @Nullable String checkStack(final JsonNode stack, final String chartType, final String sbase) {
        if (!present(stack)) {
            return null;
        }
        if (below130()) {
            err.accept(sbase + "/stack", "'stack' requires metadataVersion 1.30+");
        } else if (!stack.isTextual() || stack.asText().isEmpty()) {
            err.accept(sbase + "/stack", "'stack' must be a non-empty string");
        } else if (!STACKABLE.contains(chartType)) {
            err.accept(sbase + "/stack", "'stack' applies only to line, area and bar charts");
        } else {
            return stack.asText();
        }
        return null;
    }

    /** The series' axis side, {@code left} unless a valid {@code right} is declared. */
    private String checkSide(final JsonNode side, final String chartType, final String sbase) {
        if (!present(side)) {
            return "left";
        }
        if (below130()) {
            err.accept(sbase + "/yAxis", "'yAxis' requires metadataVersion 1.30+");
        } else if (!TWO_AXES.contains(chartType)) {
            err.accept(sbase + "/yAxis", "'yAxis' does not apply to a " + chartType + " chart");
        } else if (!side.isTextual() || !AXIS_SIDES.contains(side.asText())) {
            err.accept(sbase + "/yAxis", "'yAxis' must be 'left' or 'right': " + side);
        } else {
            return side.asText();
        }
        return "left";
    }

    /** T27 {@code yAxes}: the axis names, with no unknown key and no right axis nothing draws on. */
    private void checkYAxes(final JsonNode yAxes, final String chartType, final boolean anyRight, final String path) {
        if (!present(yAxes)) {
            return;
        }
        if (below130()) {
            err.accept(path, "'yAxes' requires metadataVersion 1.30+");
            return;
        }
        if (!TWO_AXES.contains(chartType)) {
            err.accept(path, "'yAxes' does not apply to a " + chartType + " chart");
            return;
        }
        if (!yAxes.isObject()) {
            err.accept(path, "'yAxes' must be an object");
            return;
        }
        for (final Map.Entry<String, JsonNode> entry : yAxes.properties()) {
            checkYAxis(entry.getKey(), entry.getValue(), path);
        }
        if (yAxes.has("right") && !anyRight) {
            err.accept(path + "/right", "'yAxes.right' is declared but no series is on the right axis");
        }
    }

    /** One {@code yAxes} entry: a known side, an object, and only a string {@code name} in it. */
    private void checkYAxis(final String side, final JsonNode block, final String path) {
        if (!AXIS_SIDES.contains(side)) {
            err.accept(path + "/" + side, "unknown key in 'yAxes': " + side);
            return;
        }
        if (!block.isObject()) {
            err.accept(path + "/" + side, "'yAxes." + side + "' must be an object");
            return;
        }
        for (final Map.Entry<String, JsonNode> field : block.properties()) {
            final String key = field.getKey();
            if (!"name".equals(key)) {
                err.accept(path + "/" + side + "/" + key, "unknown key in 'yAxes." + side + "': " + key);
            }
        }
        final JsonNode name = block.path("name");
        if (present(name) && !name.isTextual()) {
            err.accept(path + "/" + side + "/name", "'yAxes." + side + ".name' must be a string");
        }
    }

    /**
     * The scatter (features/charts/scatter.md T28): rows-as-points over a row window, so the history and
     * fan-out keys and a trailing range mean nothing, and a {@code category} x is not plottable (T21).
     */
    private void validateScatter(final JsonNode config, final String table, final String base) {
        final JsonNode xAxis = config.path("xAxis");
        if ("category".equals(xAxis.path("type").asText(""))) {
            err.accept(base + "/config/xAxis/type", "a scatter x-axis must be 'value' or 'time'");
        }
        for (final String key : List.of("range", "ranges")) {
            if (present(xAxis.path(key))) {
                err.accept(base + "/config/xAxis/" + key, "'xAxis." + key + "' does not apply to a scatter chart");
            }
        }
        refuse(config, NO_HISTORY_KEYS, "scatter", base);
        final JsonNode block = config.path("scatter");
        if (!present(block)) {
            return;
        }
        final String path = base + "/config/scatter";
        if (!block.isObject()) {
            err.accept(path, "'scatter' must be an object");
            return;
        }
        refuseUnknownKeys(block, SCATTER_KEYS, "scatter", path);
        ChartColumns.checkBinding(block.path("label"), path + "/label", "label", ChartColumns.SERIES_KEY_TYPES,
                columns.of(table), err);
        checkInteger(block.path("limit"), path + "/limit", "scatter limit", MAX_ROW_LIMIT);
    }

    /**
     * The histogram (features/charts/histogram.md T29): a numeric column binned over a fixed range or the
     * data's own extent. It is not cartesian, so every cartesian key is refused (doc 16 G2).
     */
    private void validateHistogram(final JsonNode config, final String table, final String base) {
        refuse(config, CARTESIAN_KEYS, "histogram", base);
        refuse(config, NO_HISTORY_KEYS, "histogram", base);
        final JsonNode block = config.path("histogram");
        final String path = base + "/config/histogram";
        if (!present(block)) {
            err.accept(path, "a histogram chart requires a 'histogram' binding");
            return;
        }
        if (!block.isObject()) {
            err.accept(path, "'histogram' must be an object");
            return;
        }
        refuseUnknownKeys(block, HISTOGRAM_KEYS, "histogram", path);
        final JsonNode column = block.path("column");
        if (!present(column) || (column.isTextual() && column.asText().isEmpty())) {
            err.accept(path + "/column", "a histogram requires a 'column'");
        } else {
            ChartColumns.checkBinding(column, path + "/column", "histogram", ChartColumns.NUMERIC,
                    columns.of(table), err);
        }
        checkInteger(block.path("bins"), path + "/bins", "histogram bins", MAX_BINS);
        checkInteger(block.path("limit"), path + "/limit", "histogram limit", MAX_ROW_LIMIT);
        checkRange(block, path);
    }

    /**
     * The heatmap's matrix binding (features/charts/heatmap.md T31, metadataVersion 1.31): {@code x} and
     * {@code y} categories of any type but {@code bytes}, a numeric {@code value}, the histogram's fixed
     * range rule for the colour scale, and the T30 row window. Like the histogram it replaces
     * {@code xAxis}/{@code series}, so the cartesian keys are refused (doc 16 G2).
     */
    private void validateHeatmap(final JsonNode config, final String table, final String base) {
        refuse(config, CARTESIAN_KEYS, "heatmap", base);
        refuse(config, NO_HISTORY_KEYS, "heatmap", base);
        final JsonNode block = config.path("heatmap");
        final String path = base + "/config/heatmap";
        if (!present(block)) {
            err.accept(path, "a heatmap chart requires a 'heatmap' binding");
            return;
        }
        if (!block.isObject()) {
            err.accept(path, "'heatmap' must be an object");
            return;
        }
        refuseUnknownKeys(block, HEATMAP_KEYS, "heatmap", path);
        final Map<String, String> tableColumns = columns.of(table);
        for (final String axis : List.of("x", "y")) {
            requireBinding(block.path(axis), path + "/" + axis, "heatmap " + axis, ChartColumns.SERIES_KEY_TYPES,
                    tableColumns);
        }
        requireBinding(block.path("value"), path + "/value", "heatmap value", ChartColumns.NUMERIC, tableColumns);
        checkInteger(block.path("limit"), path + "/limit", "heatmap limit", MAX_ROW_LIMIT);
        checkRange(block, path);
    }

    /** A required 1.31 binding: present and non-empty, then {@link ChartColumns#checkBinding}. */
    private void requireBinding(final JsonNode ref, final String path, final String role, final Set<String> accepted,
            final @Nullable Map<String, String> tableColumns) {
        if (!present(ref) || (ref.isTextual() && ref.asText().isEmpty())) {
            err.accept(path, "a " + role + " column is required");
        } else {
            ChartColumns.checkBinding(ref, path, role, accepted, tableColumns, err);
        }
    }

    /** A fixed range (histogram bins, heatmap scale): both or neither, numbers, {@code min < max}, finite width. */
    private void checkRange(final JsonNode block, final String path) {
        final JsonNode min = block.path("min");
        final JsonNode max = block.path("max");
        if (!present(min) && !present(max)) {
            return;
        }
        if (present(min) != present(max)) {
            err.accept(path, "'min' and 'max' must be declared together");
            return;
        }
        boolean numbers = true;
        for (final String bound : List.of("min", "max")) {
            if (!block.path(bound).isNumber()) {
                err.accept(path + "/" + bound, "'" + bound + "' must be a number");
                numbers = false;
            }
        }
        if (!numbers) {
            return;
        }
        final double low = min.asDouble();
        final double high = max.asDouble();
        if (!(low < high)) {
            err.accept(path, "'min' must be less than 'max' (min=" + low + ", max=" + high + ")");
        } else if (!Double.isFinite(high - low)) {
            // -1e308 and 1e308 are each finite, but a bin width derived from their difference is not.
            err.accept(path, "'max' - 'min' must be finite (min=" + low + ", max=" + high + ")");
        }
    }

    /** An optional integer in {@code 1..max} (the pie {@code limit} precedent: 2.5 is refused). */
    private void checkInteger(final JsonNode node, final String path, final String what, final int max) {
        // canConvertToLong: an integer beyond a long (a BigIntegerNode) would otherwise wrap through asLong.
        if (present(node) && (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < 1
                || node.asLong() > max)) {
            err.accept(path, what + " must be an integer in 1.." + max + ": " + node);
        }
    }

    /** Each of {@code keys} a {@code chartType} does not honor, refused when present (doc 16 G2). */
    private void refuse(final JsonNode config, final List<String> refused, final String chartType, final String base) {
        for (final String key : refused) {
            if (present(config.path(key))) {
                err.accept(base + "/config/" + key, "'" + key + "' does not apply to a " + chartType + " chart");
            }
        }
    }

    /**
     * The cartesian and history keys on a pie or gauge (#348): refused from 1.30, and below it accepted and
     * ignored, as they were when those versions were current (the #343 fence for a foreign pie or gauge block).
     */
    private void refuseCartesianFrom130(final JsonNode config, final String chartType, final String base) {
        if (!below130()) {
            refuse(config, CARTESIAN_KEYS, chartType, base);
            refuse(config, NO_HISTORY_KEYS, chartType, base);
        }
    }

    /** Another chart type's binding block (#343); an unknown chart type is already refused above. */
    private void refuseForeignBlocks(final JsonNode config, final String chartType, final String base) {
        if (!CHART_TYPES.contains(chartType)) {
            return;
        }
        for (final String block : TYPE_BLOCKS) {
            if (!block.equals(chartType) && !(below130() && PRE_130_BLOCKS.contains(block))) {
                refuse(config, List.of(block), chartType, base);
            }
        }
    }

    private void refuseUnknownKeys(final JsonNode block, final Set<String> known, final String name,
            final String path) {
        for (final Map.Entry<String, JsonNode> field : block.properties()) {
            final String key = field.getKey();
            if (!known.contains(key)) {
                err.accept(path + "/" + key, "unknown key in '" + name + "': " + key);
            }
        }
    }

    /**
     * titlePosition (features/charts/gauge.md T19, #132, metadataVersion 1.5+): where a view type that
     * DRAWS the region's name itself puts it. Top-level beside {@link #validateLegendPosition} —
     * presentation, not a per-type binding, so the next self-labelling type reuses it. Declaring it where
     * nothing draws a name is legal but inert (the mirror of legendPosition, which gauge and pie validate
     * but ignore).
     */
    private void validateTitlePosition(final JsonNode config, final String base) {
        final JsonNode titlePosition = config.path("titlePosition");
        if (!present(titlePosition)) {
            return;
        }
        if (MetadataVersions.below(version, 1, 5)) {
            err.accept(base + "/config/titlePosition", "titlePosition requires metadataVersion 1.5+");
            return;
        }
        if (!"top".equals(titlePosition.asText()) && !"bottom".equals(titlePosition.asText())) {
            err.accept(base + "/config/titlePosition",
                    "titlePosition must be 'top' or 'bottom': " + titlePosition.asText());
        }
    }

    /** legendPosition (charts.md T13, #117): optional; when present it must be the enum. */
    private void validateLegendPosition(final JsonNode config, final String base) {
        final JsonNode legendPosition = config.path("legendPosition");
        if (present(legendPosition)
                && !"top".equals(legendPosition.asText())
                && !"bottom".equals(legendPosition.asText())) {
            err.accept(base + "/config/legendPosition",
                    "legendPosition must be 'top' or 'bottom': " + legendPosition.asText());
        }
    }

    /**
     * The x-axis kind + trailing range (features/charts.md T21/T22, #137, metadataVersion 1.7).
     *
     * <p>"Range" means a different thing per axis kind, so the grammar is type-aware: a DURATION for
     * {@code time} ({@code 30s}/{@code 5m}/{@code 1h}/{@code 1d}), a positive NUMBER for {@code value}. A
     * {@code category} axis takes none at all — its x values never reach a client series buffer (the data
     * plane coerces x to a number), so a span would clip against numbers that do not exist, and accepting
     * the declaration would let an author ship something that silently does nothing.
     *
     * <p>The unknown-kind case is an ERROR here while the client leniently falls back to {@code time} —
     * the recorded ADR-0015 asymmetry (strict at publish, tolerant at render), pinned by the charts drift
     * vectors.
     */
    private void validateXAxisRange(final JsonNode xAxis, final String base) {
        final JsonNode typeNode = xAxis.path("type");
        final String type = present(typeNode) ? typeNode.asText("") : "time";
        if (!X_AXIS_TYPES.contains(type)) {
            err.accept(base + "/type", "unknown x-axis type: " + type
                    + " (known: " + new TreeSet<>(X_AXIS_TYPES) + ")");
            return;
        }
        validateRangeList(xAxis, base, type);
        final JsonNode range = xAxis.path("range");
        if (!present(range)) {
            return;
        }
        if (MetadataVersions.below(version, 1, 7)) {
            err.accept(base + "/range", "xAxis.range requires metadataVersion 1.7+");
            return;
        }
        if ("category".equals(type)) {
            err.accept(base + "/range", "xAxis.range is not supported on a 'category' axis");
            return;
        }
        // Through the SAME parse the list uses (rather than a second copy of the grammar): the two drifted
        // the first time they were written separately — the single range accepted an absurd duration the
        // list rejected as non-finite.
        rangeSpan(range, type, base + "/range");
    }

    /**
     * The selectable range list (features/charts.md T24, #137, metadataVersion 1.8). Same per-kind grammar
     * as {@code range}, and three rules the control depends on:
     *
     * <ul>
     * <li>no DUPLICATE spans — the control carries a resolved span, so {@code ["60s", "1m"]} cannot
     * round-trip through one; collapsing them silently would drop an entry the author wrote, so it is an
     * error;</li>
     * <li>a declared {@code range} must be a MEMBER of the list, or the control opens unable to represent
     * the state the chart is in;</li>
     * <li>a non-empty array — an empty one declares a control with nothing to choose.</li>
     * </ul>
     */
    private void validateRangeList(final JsonNode xAxis, final String base, final String type) {
        final JsonNode ranges = xAxis.path("ranges");
        if (!present(ranges)) {
            return;
        }
        if (MetadataVersions.below(version, 1, 8)) {
            err.accept(base + "/ranges", "xAxis.ranges requires metadataVersion 1.8+");
            return;
        }
        if (!ranges.isArray() || ranges.isEmpty()) {
            err.accept(base + "/ranges", "xAxis.ranges must be a non-empty array");
            return;
        }
        if ("category".equals(type)) {
            err.accept(base + "/ranges", "xAxis.ranges is not supported on a 'category' axis");
            return;
        }
        final Set<Double> spans = new LinkedHashSet<>();
        for (int i = 0; i < ranges.size(); i++) {
            final Double span = rangeSpan(ranges.get(i), type, base + "/ranges/" + i);
            if (span != null && !spans.add(span)) {
                err.accept(base + "/ranges/" + i, "duplicate range: " + ranges.get(i).asText());
            }
        }
        final JsonNode range = xAxis.path("range");
        if (present(range)) {
            final Double declared = rangeSpan(range, type, null);
            if (declared != null && !spans.contains(declared)) {
                err.accept(base + "/range", "the default xAxis.range must be one of xAxis.ranges: "
                        + range.asText());
            }
        }
    }

    /**
     * One range's span in the axis kind's own units, or null when it does not parse. Reports the grammar
     * error at {@code errPath} when given one (the list checks each entry); a null path means "just tell
     * me the span" — the caller has already reported, or is cross-checking.
     */
    private @Nullable Double rangeSpan(final JsonNode node, final String type, final @Nullable String errPath) {
        if ("value".equals(type)) {
            if (node.isNumber() && Double.isFinite(node.asDouble()) && node.asDouble() > 0) {
                return node.asDouble();
            }
            if (errPath != null) {
                err.accept(errPath, "a 'value' axis range must be a positive number: " + node.asText());
            }
            return null;
        }
        // The pattern admits any digit count, so an absurd but syntactically valid duration
        // ("9999999999999999999s") would overflow a long — parsed leniently to a double so an over-large
        // range is a validation ERROR below, never an exception escaping the validator.
        if (node.isTextual() && RANGE_DURATION.matcher(node.asText()).matches()) {
            final String text = node.asText();
            final double count = Double.parseDouble(text.substring(0, text.length() - 1));
            final double span = count * Objects.requireNonNull(RANGE_UNIT_MS.get(text.charAt(text.length() - 1)),
                    "RANGE_DURATION admits only a unit RANGE_UNIT_MS maps");
            if (Double.isFinite(span)) {
                return span;
            }
        }
        if (errPath != null) {
            err.accept(errPath, "a 'time' axis range must be a duration like '5m' "
                    + "(<positive integer><s|m|h|d>): " + node.asText());
        }
        return null;
    }

    /**
     * The gauge binding (features/charts/gauge.md T16, #123): {@code gauge.keyValue} selects the row whose
     * SINGLE declared key column equals it (keyless/composite-key tables rejected — the key→column
     * derivation must be unambiguous), {@code gauge.column} is the bound value. For source tables, and
     * virtual ones when the inputs carry their schema (#272), the key entry and column must be declared
     * and the column numeric. A linking {@code filter} OR {@code resubscribe} consume is rejected: both
     * overlay reactions replace the filter wholesale (the design-review round-2 hazard), and a
     * single-value dial has no scope for a link to re-point.
     */
    private void validateGauge(final JsonNode view, final JsonNode config, final String table, final String base) {
        refuseCartesianFrom130(config, "gauge", base);
        final JsonNode gauge = config.path("gauge");
        if (!gauge.isObject()) {
            err.accept(base + "/config/gauge", "a gauge chart requires a 'gauge' binding");
            return;
        }
        final JsonNode keyValue = gauge.path("keyValue");
        if (!keyValue.isTextual() || keyValue.asText().isEmpty()) {
            // Jackson coerces a JSON number to text, but the client's strict parse drops the binding —
            // accepting it here would let a server-valid doc be silently altered at runtime (the
            // validateLinkRules precedent).
            err.accept(base + "/config/gauge/keyValue", "gauge requires a non-empty string 'keyValue'");
        }
        final JsonNode columnNode = gauge.path("column");
        final String column = columnNode.isTextual() ? columnNode.asText() : "";
        if (column.isEmpty()) {
            err.accept(base + "/config/gauge/column", "gauge requires a string 'column'");
        }
        if ((!gauge.path("min").isMissingNode() && !gauge.path("min").isNumber())
                || (!gauge.path("max").isMissingNode() && !gauge.path("max").isNumber())) {
            err.accept(base + "/config/gauge", "gauge min/max must be numbers");
        }
        checkGaugeTable(table, column, base);
        final double min = gauge.path("min").asDouble(0);
        final double max = gauge.path("max").asDouble(GAUGE_DEFAULT_MAX);
        if (min >= max) {
            err.accept(base + "/config/gauge", "gauge requires min < max (min=" + min + ", max=" + max + ")");
        }
        refuseOverlayConsumes(view, base);
    }

    /** A gauge's linking may not declare an overlay consume, which would replace its row binding. */
    private void refuseOverlayConsumes(final JsonNode view, final String base) {
        for (final JsonNode consume : view.path("linking").path("consumes")) {
            final String reaction = consume.path("reaction").asText("");
            // BOTH overlay reactions replace the subscription filter wholesale (the link coordinator treats
            // filter and resubscribe as one overlay path) — either would clobber the row binding.
            if ("resubscribe".equals(reaction) || "filter".equals(reaction)) {
                err.accept(base + "/linking", "a gauge view cannot declare a '" + reaction
                        + "' consume (the subscription filter IS the row binding)");
            }
        }
    }

    /**
     * The gauge's table half: exactly one declared key column, itself declared, and a numeric bound
     * {@code column} — the column checks only when the table's schema is known.
     */
    private void checkGaugeTable(final String table, final String column, final String base) {
        final List<String> keyColumns = keys.of(table);
        if (keyColumns != null && keyColumns.size() != 1) {
            // key[] is declared on BOTH table kinds — this rule never skips (a virtual table slipping
            // through yielded an unfiltered subscribe behind a forever-awaiting dial).
            err.accept(base + "/config/gauge", "gauge requires a table with exactly one declared key "
                    + "column (found " + keyColumns.size() + " on '" + table + "')");
        }
        final Map<String, String> tableColumns = columns.of(table);
        if (tableColumns != null && keyColumns != null) {
            if (keyColumns.size() == 1 && !tableColumns.containsKey(keyColumns.get(0))) {
                err.accept(base + "/config/gauge", "table '" + table + "' key column '" + keyColumns.get(0)
                        + "' is not a declared column");
            }
            if (!column.isEmpty() && !tableColumns.containsKey(column)) {
                err.accept(base + "/config/gauge/column", "unknown column: " + column);
            } else if (!column.isEmpty() && !ChartColumns.NUMERIC.contains(tableColumns.get(column))) {
                err.accept(base + "/config/gauge/column", "gauge column '" + column
                        + "' must be numeric (int64/float64/decimal), is: " + tableColumns.get(column));
            }
        }
    }

    /**
     * The pie binding (features/charts/pie.md T18, #124): rows-as-slices — {@code category} labels,
     * numeric {@code value} sizes, top-N membership via the server-sorted window ({@code limit} 1..50,
     * default 10). For source tables, and virtual ones when the inputs carry their schema (#272), both
     * columns must be declared and {@code value} numeric.
     */
    private void validatePie(final JsonNode config, final String table, final String base) {
        refuseCartesianFrom130(config, "pie", base);
        final JsonNode pie = config.path("pie");
        if (!pie.isObject()) {
            err.accept(base + "/config/pie", "a pie chart requires a 'pie' binding");
            return;
        }
        final JsonNode category = pie.path("category");
        if (!category.isTextual() || category.asText().isEmpty()) {
            err.accept(base + "/config/pie/category", "pie requires a non-empty string 'category'");
        }
        final JsonNode valueNode = pie.path("value");
        final String value = valueNode.isTextual() ? valueNode.asText() : "";
        if (value.isEmpty()) {
            err.accept(base + "/config/pie/value", "pie requires a string 'value'");
        }
        final Map<String, String> tableColumns = columns.of(table);
        if (tableColumns != null) {
            checkPieColumns(category, value, tableColumns, base);
        }
        final JsonNode limit = pie.path("limit");
        if (!limit.isMissingNode() && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.asInt() < 1 || limit.asInt() > MAX_PIE_LIMIT)) {
            err.accept(base + "/config/pie/limit", "pie limit must be an integer in 1..50: " + limit);
        }
    }

    /** The pie's columns, once the table's schema is known: both declared, and {@code value} numeric. */
    private void checkPieColumns(final JsonNode category, final String value, final Map<String, String> tableColumns,
            final String base) {
        if (category.isTextual() && !category.asText().isEmpty()
                && !tableColumns.containsKey(category.asText())) {
            err.accept(base + "/config/pie/category", "unknown column: " + category.asText());
        }
        if (!value.isEmpty() && !tableColumns.containsKey(value)) {
            err.accept(base + "/config/pie/value", "unknown column: " + value);
        } else if (!value.isEmpty() && !ChartColumns.NUMERIC.contains(tableColumns.get(value))) {
            err.accept(base + "/config/pie/value", "pie value column '" + value
                    + "' must be numeric (int64/float64/decimal), is: " + tableColumns.get(value));
        }
    }
}
