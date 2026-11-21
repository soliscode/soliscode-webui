/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.icu.text.SimpleDateFormat;
import com.ibm.icu.util.TimeZone;
import com.ibm.icu.util.ULocale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The Java half of the shared LDML date vectors (ADR-0034 §6).
 *
 * <p>Same three parties as the decimal corpus: ICU4J renders each case, {@link DatePattern} must
 * accept each pattern, and the TypeScript engine renders the same cases in its own suite.
 *
 * <p>With one asymmetry that matters. ICU formats a {@link Date}, which is millisecond-precision,
 * so it <strong>cannot</strong> render a fraction field wider than three digits: it zero-pads, giving
 * {@code .197000} where a correct implementation reading the epoch-MICROSECOND carrier gives
 * {@code .197231}. Generating those rows from the oracle would pin the wrong answer and a correct
 * implementation would fail its own test — so they are authored by hand and marked
 * {@code oracle: false}, the same treatment {@code halfCeil}/{@code halfFloor} get in
 * {@code decimal.json}.
 */
class DateVectorTest {

    private static final Path VECTORS = Path.of("..", "..", "metadata", "vectors", "format", "date.json");
    private static final Path REJECTS =
            Path.of("..", "..", "metadata", "vectors", "format", "date-rejects.json");

    private record Vector(String name, String pattern, long micros, String locale, String zone,
            String expect, boolean oracle) {
    }

    private record Reject(String name, String pattern, boolean icuRejects, String stricterThanIcu) {
    }

    private static List<Vector> load() throws IOException {
        final JsonNode root = new ObjectMapper().readTree(Files.readString(VECTORS));
        final List<Vector> out = new ArrayList<>();
        for (final JsonNode node : root.path("cases")) {
            out.add(new Vector(
                    node.path("name").asText(),
                    node.path("pattern").asText(),
                    Long.parseLong(node.path("micros").asText()),
                    node.path("locale").asText(),
                    node.path("timeZone").asText(),
                    node.path("expect").asText(),
                    node.path("oracle").asBoolean()));
        }
        return out;
    }

    private static List<Reject> loadRejects() throws IOException {
        final JsonNode root = new ObjectMapper().readTree(Files.readString(REJECTS));
        final List<Reject> out = new ArrayList<>();
        for (final JsonNode node : root.path("cases")) {
            out.add(new Reject(
                    node.path("name").asText(),
                    node.path("pattern").asText(),
                    node.path("icuRejects").asBoolean(),
                    node.path("stricterThanIcu").asText(null)));
        }
        return out;
    }

    static Stream<Vector> oracleCases() throws IOException {
        return load().stream().filter(Vector::oracle);
    }

    static Stream<Vector> everyCase() throws IOException {
        return load().stream();
    }

    static Stream<Reject> rejectCases() throws IOException {
        return loadRejects().stream();
    }

    /** The reference implementation agrees with the fixture, so the TypeScript side can trust it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("oracleCases")
    void icuRendersWhatTheFixtureExpects(final Vector vector) {
        final SimpleDateFormat format =
                new SimpleDateFormat(vector.pattern(), new ULocale(vector.locale().replace('-', '_')));
        format.setTimeZone(TimeZone.getTimeZone(vector.zone()));
        assertEquals(vector.expect(), format.format(new Date(Math.floorDiv(vector.micros(), 1000L))),
                "ICU4J disagrees with the fixture for pattern " + vector.pattern());
    }

    /** Every pattern the client is expected to render must also pass publish. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("everyCase")
    void datePatternAcceptsEveryVector(final Vector vector) {
        DatePattern.check(vector.pattern());
    }

    /** ...and every pattern in the rejection corpus must be refused. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectCases")
    void datePatternRefusesEveryRejection(final Reject reject) {
        assertThrows(IllegalArgumentException.class, () -> DatePattern.check(reject.pattern()),
                "DatePattern accepted a pattern the corpus says it must refuse: '" + reject.pattern() + "'");
    }

    /**
     * The corpus's record of what ICU does is true.
     *
     * <p>Without this the {@code icuRejects} flags are decoration — and here they carry more weight
     * than in the decimal corpus, because ICU's {@code SimpleDateFormat} refuses almost nothing, so
     * nearly every row is deliberate extra strictness whose justification is the only thing
     * distinguishing it from a bug.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectCases")
    void theRejectionCorpusRecordsIcuCorrectly(final Reject reject) {
        boolean icuRejected;
        try {
            new SimpleDateFormat(reject.pattern());
            icuRejected = false;
        } catch (final RuntimeException e) {
            icuRejected = true;
        }
        if (icuRejected != reject.icuRejects()) {
            fail("the corpus says ICU " + (reject.icuRejects() ? "rejects" : "accepts") + " '"
                    + reject.pattern() + "' but ICU " + (icuRejected ? "rejects" : "accepts") + " it");
        }
        if (!reject.icuRejects()) {
            assertTrue(reject.stricterThanIcu() != null && !reject.stricterThanIcu().isBlank(),
                    "'" + reject.pattern() + "' is refused although ICU accepts it, with no reason given");
        }
    }

    /**
     * Only a sub-millisecond fraction may opt out of the oracle.
     *
     * <p>A LIST, not a set, and matched against the pattern rather than counted: the exception has to
     * stay an exception, or a future row that disagrees with ICU could be made to pass by marking it
     * {@code oracle: false} and the fixture would quietly stop being a cross-check.
     */
    @Test
    void onlySubMillisecondRowsOptOut() throws IOException {
        final List<Vector> all = load();
        assertTrue(all.size() >= 60, "rows have been removed from the corpus: " + all.size());
        final List<Vector> excluded = all.stream().filter(v -> !v.oracle()).toList();
        assertTrue(!excluded.isEmpty(), "the sub-millisecond rows are missing entirely");
        for (final Vector vector : excluded) {
            assertTrue(vector.pattern().matches(".*S{4,9}.*"),
                    vector.pattern() + " opts out of the oracle without a fraction field beyond 3 digits");
        }
    }

    /** Every field symbol the grammar accepts carries at least one vector. */
    @Test
    void everyFieldSymbolIsExercised() throws IOException {
        final List<Vector> all = load();
        final StringBuilder missing = new StringBuilder();
        for (final char symbol : "GyQMdEahHKkmsSzZX".toCharArray()) {
            if (all.stream().noneMatch(v -> v.pattern().indexOf(symbol) >= 0)) {
                missing.append(symbol);
            }
        }
        assertEquals("", missing.toString(), "field symbols with no vector: " + missing);
    }
}
