/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-language roots fixture (#299, ADR-0048 D2): the SAME
 * {@code metadata/vectors/expr-roots/roots.json} the TypeScript {@code roots.vectors.test.ts} runs. It pins
 * {@link ExprParser#rootsOf} and {@link ExprParser#membersOf}, which the pack-view command mapping check
 * relies on, against the TS AST walks ({@code rootsOf}, {@code memberPathsOf}).
 */
class ExprRootsVectorTest {

    private static final Path VECTOR_FILE = Path.of("../../metadata/vectors/expr-roots/roots.json");

    private static JsonNode cases() throws IOException {
        return new ObjectMapper().readTree(VECTOR_FILE.toFile()).path("cases");
    }

    @TestFactory
    Stream<DynamicTest> everyCaseMatches() throws IOException {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode c : cases()) {
            final String expr = c.path("expr").asText();
            tests.add(DynamicTest.dynamicTest(c.path("name").asText(), () -> {
                assertDoesNotThrow(() -> ExprParser.check(expr), "every fixture source parses");
                assertEquals(strings(c.path("roots")), ExprParser.rootsOf(expr), "roots of " + expr);
                for (final Map.Entry<String, JsonNode> member : c.path("members").properties()) {
                    final Optional<Set<String>> expected = member.getValue().isNull()
                            ? Optional.empty()
                            : Optional.of(strings(member.getValue()));
                    assertEquals(expected, ExprParser.membersOf(expr, member.getKey()),
                            "members of " + member.getKey() + " in " + expr);
                }
            }));
        }
        return tests.stream();
    }

    @Test
    void theFixtureIsActuallyPopulated() throws IOException {
        assertTrue(cases().size() >= 20, "the roots fixture lost cases");
    }

    private static Set<String> strings(final JsonNode array) {
        final Set<String> out = new TreeSet<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }
}
