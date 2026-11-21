/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The column bindings of a cartesian chart (line, area, bar) are checked against the bound
 * table's columns at publish (features/charts.md T9, ADR-0045 D6, #272).
 *
 * <p>Every column a cartesian chart names must exist, with a type the renderer can draw. The accepted
 * types follow what the client actually does with each binding ({@code chart-stream.ts}):
 * <ul>
 *   <li><b>x</b> ({@code xAxis.column}) is converted with {@code toNum} on every axis kind, so it must be
 *       numeric or a timestamp. A string x renders only when its text happens to parse as a number.</li>
 *   <li><b>y</b> ({@code series[].column}) likewise: numeric.
 *       A string y holding numeric text renders today; it is refused deliberately (ADR-0045 D6 item 3,
 *       no known document uses it).</li>
 *   <li><b>{@code seriesKey}</b> becomes the series name through {@code String(value)}, so any type but
 *       {@code bytes}. It must EXIST: a missing one silently fans out one series per row.</li>
 * </ul>
 *
 * <p>Columns of a table whose schema is unknown ({@code columns == null}: a virtual table validated
 * without inputs) are not checked. Gauge and pie keep their own rules in {@code ChartRules}, now
 * fed the same columns.
 *
 * <p>Candlestick is not a core chart type any more: it moved to the finance pack (ADR-0045 D9, #274),
 * whose slots carry its column rules. Publish refuses the old chart type, and its {@code ohlc} and
 * {@code volume} series bindings, with a pointer to the new view type: the client would otherwise ignore
 * them and draw a line chart with no data.
 */
final class ChartColumns {

    static final Set<String> NUMERIC = Set.of("int64", "float64", "decimal");
    static final Set<String> X_TYPES = Set.of("int64", "float64", "decimal", "timestamp");
    static final Set<String> SERIES_KEY_TYPES =
            Set.of("string", "enum", "int64", "float64", "decimal", "bool", "timestamp");

    /** The chart type that moved, and where to. */
    static final String CANDLESTICK = "candlestick";
    static final String MOVED = "moved to the finance pack: use type finance.candlestick";
    private static final String[] CANDLESTICK_BINDINGS = {"ohlc", "volume"};

    private ChartColumns() {
    }

    /** A series binding only the old candlestick read, refused with the pointer (ADR-0045 D9). */
    static void refuseCandlestickBindings(final JsonNode series, final String sbase,
            final BiConsumer<String, String> err) {
        for (final String binding : CANDLESTICK_BINDINGS) {
            if (!series.path(binding).isMissingNode()) {
                err.accept(sbase + "/" + binding, "'" + binding + "' is a candlestick binding; candlestick " + MOVED);
            }
        }
    }

    static void checkCartesian(final JsonNode config, final String base, final @Nullable Map<String, String> columns,
            final BiConsumer<String, String> err) {
        if (columns == null) {
            return;
        }
        check(config.path("xAxis").path("column"), base + "/config/xAxis/column", "x-axis", X_TYPES,
                columns, err);
        check(config.path("seriesKey"), base + "/config/seriesKey", "seriesKey", SERIES_KEY_TYPES, columns,
                err);
        final JsonNode series = config.path("series");
        for (int s = 0; s < series.size(); s++) {
            final JsonNode ser = series.get(s);
            final String sbase = base + "/config/series/" + s;
            check(ser.path("column"), sbase + "/column", "series", NUMERIC, columns, err);
        }
    }

    /**
     * A 1.30 binding (the scatter label, the histogram's bound column, #280): like {@link #check},
     * but a present non-string is refused even when the table's columns are unknown. The cartesian
     * bindings keep {@link #check}'s skip, which predates the rule; a new binding has no such history.
     */
    static void checkBinding(final JsonNode ref, final String path, final String role, final Set<String> accepted,
            final @Nullable Map<String, String> columns, final BiConsumer<String, String> err) {
        if (columns != null) {
            check(ref, path, role, accepted, columns, err);
        } else if (!ref.isMissingNode() && !ref.isNull() && !ref.isTextual()) {
            err.accept(path, role + " binding must be a string column id, is: " + ref.getNodeType());
        }
    }

    /**
     * One binding. Absent, null or empty means unbound, which {@code validateChart}'s presence rules
     * judge. A PRESENT non-string is refused here: the client's {@code str()} reads it as unbound, while
     * the presence rules read it through Jackson's {@code asText} and count it as bound, so without this
     * {@code "column": 7} publishes clean and renders nothing (#272 review). A column whose declared type
     * is itself unknown already has its own error, so it is not reported twice.
     */
    private static void check(final JsonNode ref, final String path, final String role, final Set<String> accepted,
            final Map<String, String> columns, final BiConsumer<String, String> err) {
        if (ref.isMissingNode() || ref.isNull() || (ref.isTextual() && ref.asText().isEmpty())) {
            return;
        }
        if (!ref.isTextual()) {
            err.accept(path, role + " binding must be a string column id, is: " + ref.getNodeType());
            return;
        }
        final String column = ref.asText();
        final String type = columns.get(column);
        if (type == null) {
            err.accept(path, "unknown column: " + column);
        } else if (MetadataValidator.COLUMN_TYPES.contains(type) && !accepted.contains(type)) {
            err.accept(path, role + " column '" + column + "' must be one of " + new TreeSet<>(accepted)
                    + ", is: " + type);
        }
    }
}
