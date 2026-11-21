/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-language grammar drift fixture (ADR-0019 B5b-2). The SAME
 * {@code metadata/vectors/expr/expressions.json} the TypeScript {@code vectors.test.ts} runs is read here,
 * pinning the server's publish-time parse-check against the client parser.
 *
 * <p>This runner pins <strong>accept/reject parity</strong>: every case NOT marked {@code parseError} must
 * parse here, and every {@code parseError} case must be rejected. The {@code value} and {@code bool}
 * expectations are asserted against the Java evaluator by {@link ExprEvalVectorTest} (ADR-0055 D3), which
 * the server uses for command-param rules; action guards are still evaluated client-side only. Error
 * wording/positions are deliberately not pinned, so diagnostics can improve independently on either side.
 */
class ExprVectorTest {

    private static final Path VECTOR_FILE =
            Path.of("../../metadata/vectors/expr/expressions.json");

    private record ExprCase(String name, String expr, boolean parseError) { }

    private static List<ExprCase> load() {
        try {
            final JsonNode doc = new ObjectMapper().readTree(Files.readString(VECTOR_FILE));
            final List<ExprCase> cases = new ArrayList<>();
            for (final JsonNode c : doc.path("cases")) {
                cases.add(new ExprCase(
                        c.path("name").asText(),
                        c.path("expr").asText(),
                        c.path("parseError").asBoolean(false)));
            }
            return cases;
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read the shared expr vectors at " + VECTOR_FILE, e);
        }
    }

    @TestFactory
    Stream<DynamicTest> grammarVectorsMatchTheClientParser() {
        return load().stream().map(c -> DynamicTest.dynamicTest(c.name(), () -> {
            if (c.parseError()) {
                assertThrows(ExprParseException.class, () -> ExprParser.check(c.expr()),
                        "expected a parse error, which the client drops the action on: " + c.expr());
                assertFalse(ExprParser.isValid(c.expr()));
            } else {
                ExprParser.check(c.expr()); // must not throw — the client parses this fine
                assertTrue(ExprParser.isValid(c.expr()));
            }
        }));
    }

    /** The fixture must actually be reaching us — a silently-empty vector list would pass vacuously. */
    @Test
    void fixtureIsNonEmptyAndCoversBothVerdicts() {
        final List<ExprCase> cases = load();
        assertTrue(cases.size() >= 40, "expected the full shared grammar fixture, got " + cases.size());
        assertTrue(cases.stream().anyMatch(ExprCase::parseError), "no reject cases in the fixture");
        assertTrue(cases.stream().anyMatch(c -> !c.parseError()), "no accept cases in the fixture");
    }

    /** Sanity: the two bounds are enforced (the fixture pins nesting; this pins the length cap). */
    @Test
    void rejectsAnOverlongSource() {
        final String tooLong = "1 + ".repeat(600) + "1";
        assertTrue(tooLong.length() > 2000);
        assertEquals(0, assertThrows(ExprParseException.class,
                () -> ExprParser.check(tooLong)).position());
    }
}
