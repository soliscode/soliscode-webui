/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.icu.text.DecimalFormat;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The REJECTION half of the number-pattern contract (ADR-0034 §6).
 *
 * <p>A validator that accepts everything passes every acceptance test ever written, so the patterns
 * that must not parse are pinned as deliberately as the ones that must. The corpus lives in
 * {@code metadata/vectors/format/decimal-rejects.json} and the TypeScript parser is held to the same
 * list, because a pattern the server refuses and the client renders — or the reverse — is the
 * two-gate drift this design exists to avoid.
 *
 * <p>The safety requirement is <strong>one-directional</strong>: whatever ICU refuses, we refuse. The
 * converse is not required, and the fixture's {@code stricterThanIcu} cases are places we deliberately
 * refuse a pattern ICU tolerates as all-literal text.
 */
class FormatPatternRejectTest {

    private static final Path VECTORS =
            Path.of("..", "..", "metadata", "vectors", "format", "decimal-rejects.json");

    private record Reject(String name, String pattern, boolean icuRejects, String stricterThanIcu) {
    }

    private static List<Reject> load() throws IOException {
        final JsonNode root = new ObjectMapper().readTree(Files.readString(VECTORS));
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

    static Stream<Reject> cases() throws IOException {
        return load().stream();
    }

    /** Every pattern in the corpus is refused, whatever the reason it is there. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void formatPatternRefusesIt(final Reject reject) {
        assertThrows(IllegalArgumentException.class, () -> FormatPattern.check(reject.pattern()),
                "FormatPattern accepted a pattern the corpus says it must refuse: '" + reject.pattern() + "'");
    }

    /**
     * The fixture's record of what ICU does is true.
     *
     * <p>Without this the {@code icuRejects} flags are decoration: someone could flip one to make a
     * case fit, and the one-directional safety rule would quietly stop being checked against anything.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void theCorpusRecordsIcuCorrectly(final Reject reject) {
        boolean icuRejected;
        try {
            new DecimalFormat(reject.pattern());
            icuRejected = false;
        } catch (final RuntimeException e) {
            icuRejected = true;
        }
        if (icuRejected != reject.icuRejects()) {
            fail("the corpus says ICU " + (reject.icuRejects() ? "rejects" : "accepts") + " '"
                    + reject.pattern() + "' but ICU " + (icuRejected ? "rejects" : "accepts") + " it");
        }
    }

    /** A case we refuse but ICU allows must say WHY, in the fixture, where the next reader will look. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void extraStrictnessIsJustifiedInTheFixture(final Reject reject) {
        if (!reject.icuRejects()) {
            assertTrue(reject.stricterThanIcu() != null && !reject.stricterThanIcu().isBlank(),
                    "'" + reject.pattern() + "' is refused although ICU accepts it, with no `stricterThanIcu` note");
        }
    }

    /** The corpus loaded, and it actually covers both directions. */
    @Test
    void theCorpusIsNonEmptyAndCoversBothDirections() throws IOException {
        final List<Reject> all = load();
        assertTrue(all.size() >= 12, "the rejection corpus is suspiciously small: " + all.size());
        assertTrue(all.stream().anyMatch(Reject::icuRejects), "no case pins the ICU-rejects direction");
        assertTrue(all.stream().anyMatch(r -> !r.icuRejects()), "no case pins our deliberate extra strictness");
    }
}
