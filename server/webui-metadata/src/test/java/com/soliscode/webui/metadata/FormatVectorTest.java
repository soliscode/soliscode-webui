/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.icu.text.DecimalFormat;
import com.ibm.icu.text.DecimalFormatSymbols;
import com.ibm.icu.util.Currency;
import com.ibm.icu.util.ULocale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of the shared number-pattern vectors (ADR-0034 §6).
 *
 * <p>Three parties meet over one fixture: ICU4J renders each case, {@link FormatPattern} must accept
 * each pattern, and the TypeScript engine renders the same cases in its own suite. Our two hand-written
 * halves are therefore each measured against the reference implementation rather than against each
 * other — which is what two halves agreeing with one another could never establish.
 *
 * <p>ICU4J is a <strong>test-scope</strong> dependency. Nothing in the product parses or renders a
 * pattern on the server; the validator is parse-only and the rendering happens in the browser.
 */
class FormatVectorTest {

    private static final Path VECTORS = Path.of("..", "..", "metadata", "vectors", "format", "decimal.json");

    /** ECMA-402 rounding-mode names → their {@code java.math} equivalent, where one exists. */
    private static final Map<String, RoundingMode> MODES = Map.of(
            "halfExpand", RoundingMode.HALF_UP,
            "halfEven", RoundingMode.HALF_EVEN,
            "halfTrunc", RoundingMode.HALF_DOWN,
            "expand", RoundingMode.UP,
            "trunc", RoundingMode.DOWN,
            "ceil", RoundingMode.CEILING,
            "floor", RoundingMode.FLOOR);

    private record Vector(String name, String pattern, String value, String locale,
            String roundingMode, String currency, String expect, boolean oracle) {
    }

    private static List<Vector> load() throws IOException {
        final JsonNode root = new ObjectMapper().readTree(Files.readString(VECTORS));
        final List<Vector> out = new ArrayList<>();
        for (final JsonNode node : root.path("cases")) {
            out.add(new Vector(
                    node.path("name").asText(),
                    node.path("pattern").asText(),
                    node.path("value").asText(),
                    node.path("locale").asText(),
                    node.path("roundingMode").asText(null),
                    node.path("currency").asText(null),
                    node.path("expect").asText(),
                    node.path("oracle").asBoolean()));
        }
        return out;
    }

    static Stream<Vector> oracleCases() throws IOException {
        return load().stream().filter(Vector::oracle);
    }

    static Stream<Vector> everyCase() throws IOException {
        return load().stream();
    }

    /**
     * The reference implementation agrees with the fixture.
     *
     * <p>This is what makes the fixture trustworthy for the TypeScript side: a corrupted or
     * hand-edited expectation fails here, in the language that has an ICU to ask.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("oracleCases")
    void icuRendersWhatTheFixtureExpects(final Vector vector) {
        final DecimalFormat format = new DecimalFormat(
                vector.pattern(), new DecimalFormatSymbols(new ULocale(vector.locale().replace('-', '_'))));
        final RoundingMode mode = vector.roundingMode() == null
                ? RoundingMode.HALF_UP
                : MODES.get(vector.roundingMode());
        // HALF_UP explicitly, and never ICU's own default: ICU and the JDK default to half-even while
        // ADR-0034 §2 defaults to halfExpand, so a fixture row that omits `roundingMode` would
        // otherwise be pinned to the wrong answer in a way that still looks like agreement.
        format.setRoundingMode(mode.ordinal());
        if (vector.currency() != null) {
            format.setCurrency(Currency.getInstance(vector.currency()));
        }
        assertEquals(vector.expect(), format.format(new BigDecimal(vector.value())),
                "ICU4J disagrees with the fixture for pattern " + vector.pattern());
    }

    /** Every pattern the client is expected to render must also pass publish. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("everyCase")
    void formatPatternAcceptsEveryVector(final Vector vector) {
        final boolean needsCurrency = FormatPattern.check(vector.pattern());
        // Against the PATTERN, not against the fixture's `currency` field. The two track each other
        // today, but only by coincidence: a correct `¤¤¤#,##0.00` row with no code would fail the
        // field version, and replacing the affix scan with `pattern.contains("¤")` would pass it —
        // while getting `0.0'¤'`, a QUOTED currency sign, wrong.
        assertEquals(unquotedCurrencySign(vector.pattern()), needsCurrency,
                "a pattern needs a currency code exactly when it carries an unquoted '¤': "
                        + vector.pattern());
    }

    /** Whether a `¤` appears OUTSIDE quotes — which is what makes it a placeholder and not text. */
    private static boolean unquotedCurrencySign(final String pattern) {
        boolean quoted = false;
        for (int i = 0; i < pattern.length(); i++) {
            final char ch = pattern.charAt(i);
            if (ch == '\'' && i + 1 < pattern.length() && pattern.charAt(i + 1) == '\'') {
                i++;
            } else if (ch == '\'') {
                quoted = !quoted;
            } else if (ch == '¤' && !quoted) {
                return true;
            }
        }
        return false;
    }

    /**
     * The corpus was actually loaded, and every row was actually rendered.
     *
     * <p>A vector file that silently fails to load, or a {@code @MethodSource} that yields nothing,
     * looks exactly like a vector file that passes — and ADR-0034 §6's whole safety argument rests on
     * this suite not being empty.
     */
    @Test
    void theCorpusIsNonEmptyAndMostlyOracleChecked() throws IOException {
        final List<Vector> all = load();
        // Bounds close to the real size, so a deletion shows up. `> 40` against an 89-row corpus
        // let 46 rows be removed — or flipped to non-oracle — without a word.
        assertTrue(all.size() >= 85, "rows have been removed from the corpus: " + all.size());
        assertEquals(all.size() - 2, all.stream().filter(Vector::oracle).count(),
                "every row but the two mode opt-outs must be oracle-checked");
    }

    /**
     * Only the two rounding modes with no {@code java.math.RoundingMode} may opt out of the oracle.
     *
     * <p>The exception has to stay an exception. Without this, a future row that disagrees with ICU
     * could be made to pass by marking it {@code oracle: false}, and the fixture would quietly stop
     * being a cross-check at exactly the point it mattered.
     */
    @Test
    void onlyTheModesIcuCannotExpressOptOut() throws IOException {
        // A LIST, not a set. The stated purpose is that a future row cannot be made to pass by
        // marking it `oracle: false`, and a TreeSet deduped exactly that: any number of extra
        // halfCeil rows collapsed to one and the assertion stayed green. The TS twin already used
        // an array, so the two halves of one rule differed in strength — with the weaker one on the
        // side that owns the oracle.
        final List<String> excluded = new ArrayList<>();
        for (final Vector vector : load()) {
            if (!vector.oracle()) {
                excluded.add(String.valueOf(vector.roundingMode()));
            }
        }
        excluded.sort(String::compareTo);
        assertEquals(List.of("halfCeil", "halfFloor"), excluded,
                "exactly two rows may opt out of the oracle, one per mode with no java.math.RoundingMode");
        // Asserting `MODES` lacks them is a tautology once the list above is pinned — `MODES` is a
        // static literal three lines up. What is NOT tautological is that every OTHER mode used in
        // the corpus has one, which is what makes the opt-out list complete rather than arbitrary.
        for (final Vector vector : load()) {
            if (vector.oracle() && vector.roundingMode() != null) {
                assertTrue(MODES.containsKey(vector.roundingMode()),
                        vector.roundingMode() + " is oracle-checked but has no java.math.RoundingMode");
            }
        }
    }
}
