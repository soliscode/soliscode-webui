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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of the GRAMMAR-SELECTION fixture (ADR-0034 §6).
 *
 * <p>This corpus exists because the render corpora cannot reach the failure the rule prevents:
 * {@code #,##0.00} is a perfectly valid all-literal LDML pattern, so choosing the DATE grammar for it
 * renders the literal text {@code #,##0.00} in every cell — identically in both implementations, with
 * every render vector still green. Only a fixture that pins the resolved grammar can see it.
 *
 * <p>The two sides pin different halves on purpose, as they do for {@code view-params}: the server
 * REJECTS at publish, while the client has no publish step and owes the narrower contract — drop what
 * nothing in the document can explain. So a case may be a server error and still resolve a grammar on
 * the client, and the fixture records both.
 */
class GrammarVectorTest {

    private static final Path VECTORS =
            Path.of("..", "..", "metadata", "vectors", "format", "grammar.json");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Case(String name, JsonNode table, String ref, JsonNode format, JsonNode server) {
    }

    private static List<Case> load() throws IOException {
        final JsonNode root = MAPPER.readTree(Files.readString(VECTORS));
        final List<Case> out = new ArrayList<>();
        for (final JsonNode node : root.path("cases")) {
            out.add(new Case(node.path("name").asText(), node.path("table"),
                    node.path("ref").asText(), node.path("format"), node.path("server")));
        }
        return out;
    }

    static Stream<Case> cases() throws IOException {
        return load().stream();
    }

    /** The one-panel document a case describes — the same shape the TypeScript side builds. */
    private static String document(final Case testCase) {
        final ObjectNode root = MAPPER.createObjectNode();
        root.put("metadataVersion", "1.13");
        root.set("app", MAPPER.createObjectNode().put("id", "a").put("version", "1"));
        final ArrayNode sources = root.putArray("dataSources");
        sources.addObject().put("id", "s1").put("plugin", "p").put("adapterGroup", "g");

        final ArrayNode tables = root.putArray("tables");
        final boolean virtual = "virtual".equals(testCase.table().path("kind").asText());
        if (virtual) {
            final ObjectNode src = tables.addObject();
            src.put("id", "src").put("type", "source").put("source", "s1");
            src.putArray("key").add("k");
            src.putArray("columns").addObject().put("id", "k").put("type", "string");
            final ObjectNode v = tables.addObject();
            v.put("id", "t").put("type", "virtual");
            v.putArray("key").add("k");
            final ObjectNode stage = v.putArray("pipeline").addObject();
            stage.put("op", "project").put("input", "src");
            stage.putArray("columns").add("k");
        } else {
            final ObjectNode t = tables.addObject();
            t.put("id", "t").put("type", "source").put("source", "s1");
            t.putArray("key").add("k");
            final ArrayNode columns = t.putArray("columns");
            columns.addObject().put("id", "k").put("type", "string");
            for (final JsonNode column : testCase.table().path("columns")) {
                columns.addObject().put("id", column.path("id").asText())
                        .put("type", column.path("type").asText());
            }
        }

        final ObjectNode panel = root.putArray("panels").addObject();
        panel.put("id", "p").put("title", "P");
        final ObjectNode view = panel.putObject("view");
        view.put("id", "v").put("type", "table").put("table", "t");
        final ObjectNode column = view.putObject("config").putArray("columns").addObject();
        column.put("ref", testCase.ref());
        column.set("format", testCase.format());
        return root.toString();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void publishAgreesWithTheFixture(final Case testCase) {
        final List<MetadataError> errors = new MetadataValidator().validate(document(testCase));
        if (testCase.server().isTextual() && "accept".equals(testCase.server().asText())) {
            assertTrue(errors.isEmpty(), testCase.name() + " should publish but got: " + errors);
            return;
        }
        final String fragment = testCase.server().path("error").asText();
        assertTrue(errors.stream().anyMatch(e -> e.message().contains(fragment)),
                testCase.name() + " should fail with a message containing '" + fragment
                        + "' but got: " + errors);
    }

    /**
     * The fixture covers both directions and both grammars.
     *
     * <p>A selection corpus of all-accept cases would pass against a validator that never refuses,
     * and one with no {@code time} case would pass against a client that only knows numbers.
     */
    @Test
    void theFixtureCoversWhatItClaimsTo() throws IOException {
        final List<Case> all = load();
        assertTrue(all.size() >= 12, "the grammar corpus is suspiciously small: " + all.size());
        assertTrue(all.stream().anyMatch(c -> c.server().isTextual()), "no case expects a clean publish");
        assertTrue(all.stream().anyMatch(c -> !c.server().isTextual()), "no case expects a rejection");
        assertTrue(all.stream().anyMatch(c -> "virtual".equals(c.table().path("kind").asText())),
                "no case covers a virtual table, where `kind` is the only thing that can answer");
    }
}
