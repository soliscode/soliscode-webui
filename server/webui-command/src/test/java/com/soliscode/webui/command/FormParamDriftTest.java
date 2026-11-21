/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataValidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drift guard (Q3 spirit): the shared {@code param-cases} fixture is validated by BOTH this server side
 * and the client field contract (@soliscode/components compileField). If the two ever disagree on a case's
 * verdict, one side drifted from the declaration — this fails. Same JSON, both languages.
 *
 * <p>Since #320 each case's declaration also crosses both DECLARATION gates: it is wrapped in a one-command
 * document, published ({@link MetadataValidator} must accept it) and compiled ({@link CommandCatalog}), and
 * the value is checked by the COMPILED validator, not one built by hand. So a bound the gates refuse, or
 * read differently from the client (a string parsed through a double, a number misread), fails here.
 * Mutations: refuse string bounds in CommandRules → the exact-string cases fail to publish; read a string
 * bound through a double in {@code CommandRules.boundValue} → "decimal exact string maximum admits
 * itself" fails.
 */
class FormParamDriftTest {

    // Floats as BigDecimal, so a case's number bound re-serializes into the document as written.
    private static final ObjectMapper MAPPER =
            new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Path FIXTURE =
            Path.of("..", "..", "protocol", "swp", "vectors", "forms", "param-cases-v1.json");
    private static final List<String> DECLARATION_KEYS =
            List.of("type", "required", "values", "minimum", "maximum", "items");

    @TestFactory
    Stream<DynamicTest> serverValidatorMatchesTheClientContract() throws IOException {
        final JsonNode root = MAPPER.readTree(Files.readString(FIXTURE));
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode testCase : root.get("cases")) {
            final String name = testCase.get("name").asText();
            tests.add(DynamicTest.dynamicTest(name, () -> {
                final ParamValidator validator = compiled(testCase, name);
                final String type = testCase.get("type").asText();
                final Object carrierValue = "list".equals(type)
                        ? listCarrier(testCase.get("items").asText(), testCase.get("value"))
                        : carrier(type, testCase.get("value"));
                final boolean valid = validator.validate(carrierValue).isEmpty();
                assertEquals(testCase.get("valid").asBoolean(), valid, name);
            }));
        }
        assertFalse(tests.isEmpty(), "no param cases found under " + FIXTURE);
        return tests.stream();
    }

    /** The case's declaration, published and compiled as a one-command document: its compiled validator. */
    private static ParamValidator compiled(final JsonNode testCase, final String name) {
        final ObjectNode doc = MAPPER.createObjectNode();
        doc.put("metadataVersion", "1.25");
        doc.putObject("app").put("id", "forms").put("version", "1");
        doc.putArray("dataSources").addObject().put("id", "s").put("plugin", "p").put("adapterGroup", "g");
        final ObjectNode command = doc.putArray("commands").addObject();
        command.put("id", "cmd.case").put("title", "Case").put("source", "s").put("timeoutMs", 1000)
                .put("unknownOutcomeGuidance", "Check before retrying.");
        final ObjectNode param = command.putArray("params").addObject().put("id", "p");
        for (final String key : DECLARATION_KEYS) {
            if (testCase.has(key)) {
                param.set(key, testCase.get(key));
            }
        }
        final String json = doc.toString();
        final List<MetadataError> errors = new MetadataValidator().validate(json);
        assertTrue(errors.isEmpty(), () -> name + ": the declaration must publish, got " + errors);
        return CommandCatalog.compile(new AppDefinition("forms", "1", "etag", json))
                .find("cmd.case").orElseThrow().params().get(0);
    }

    /** Build a List carrier for a `list` case: each element carried as its `items` type (#67). */
    private static Object listCarrier(final String items, final JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        final List<Object> list = new ArrayList<>();
        for (final JsonNode element : value) {
            list.add(carrier(items, element));
        }
        return list;
    }

    /** Build the bound carrier value the server would see (null = the absent/missing case). */
    private static Object carrier(final String type, final JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return switch (type) {
            case "string", "enum" -> value.asText();
            case "int64" -> Long.parseLong(value.asText());
            case "float64" -> value.asDouble();
            case "decimal" -> new BigDecimal(value.asText());
            case "bool" -> value.asBoolean();
            default -> throw new IllegalArgumentException("unmapped fixture type: " + type);
        };
    }
}
