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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The evaluation half of the shared {@code metadata/vectors/expr/expressions.json} (ADR-0055 D3): every
 * {@code value} and {@code bool} expectation the TS {@code vectors.test.ts} asserts, asserted against the
 * Java evaluator, except a case marked {@code clientOnly} (the one narrower Java contract). Budget cases
 * compile in the command-rule budget mode.
 */
class ExprEvalVectorTest {

    private static final Path VECTOR_FILE = Path.of("../../metadata/vectors/expr/expressions.json");

    private static List<JsonNode> cases() {
        try {
            final JsonNode doc = new ObjectMapper().readTree(Files.readString(VECTOR_FILE));
            return StreamSupport.stream(doc.path("cases").spliterator(), false).toList();
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read the shared expr vectors at " + VECTOR_FILE, e);
        }
    }

    private static boolean evaluated(final JsonNode c) {
        return !c.path("parseError").asBoolean(false) && !c.path("clientOnly").asBoolean(false);
    }

    @TestFactory
    Stream<DynamicTest> evaluationVectorsMatchTheClientEvaluator() {
        return cases().stream().filter(ExprEvalVectorTest::evaluated)
                .map(c -> DynamicTest.dynamicTest(c.path("name").asText(), () -> run(c)));
    }

    private static void run(final JsonNode c) {
        final String src = c.path("expr").asText();
        final Expr expr = c.path("budget").asBoolean(false) ? Expr.compileBudgeted(src) : Expr.compile(src);
        @SuppressWarnings("unchecked")
        final Map<String, Object> ctx = c.has("ctx") ? (Map<String, Object>) toValue(c.path("ctx")) : Map.of();
        if (c.has("budgetExhausted")) {
            final JsonNode readAs = c.path("budgetExhausted");
            final String expected = readAs.isNull() ? null : readAs.asText();
            assertEquals(expected, assertThrows(ExprBudgetException.class, () -> expr.eval(ctx)).readAs());
            assertEquals(expected, assertThrows(ExprBudgetException.class, () -> expr.bool(ctx)).readAs());
        } else if (c.has("bool")) {
            assertEquals(c.path("bool").asBoolean(), expr.bool(ctx), src);
        } else {
            assertEquals(toValue(c.path("value")), expr.eval(ctx), src);
        }
    }

    /** A JSON value in the evaluator's domain: every number a Double; {@code $repeat} forms expanded. */
    private static Object toValue(final JsonNode node) {
        if (node.isNumber()) {
            return node.asDouble();
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isArray()) {
            final List<Object> out = new ArrayList<>();
            node.forEach(element -> out.add(toValue(element)));
            return out;
        }
        if (node.isObject()) {
            return toRecord(node);
        }
        return null;
    }

    private static Object toRecord(final JsonNode node) {
        if (node.has("$repeat")) {
            return node.path("$repeat").get(0).asText().repeat(node.path("$repeat").get(1).asInt());
        }
        if (node.has("$repeatList")) {
            return Collections.nCopies(node.path("$repeatList").get(1).asInt(),
                    node.path("$repeatList").get(0).asText());
        }
        final Map<String, Object> out = new LinkedHashMap<>();
        node.properties().forEach(e -> out.put(e.getKey(), toValue(e.getValue())));
        return out;
    }

    /** The fixture must reach us, with both kinds of expectation and the budget mode in it. */
    @Test
    void fixtureCoversValuesGuardsAndTheBudget() {
        final List<JsonNode> evaluated = cases().stream().filter(ExprEvalVectorTest::evaluated).toList();
        assertTrue(evaluated.size() >= 60, "expected the full shared fixture, got " + evaluated.size());
        assertTrue(evaluated.stream().anyMatch(c -> c.has("bool")), "no guard cases");
        assertTrue(evaluated.stream().anyMatch(c -> c.has("budgetExhausted")), "no budget cases");
    }
}
