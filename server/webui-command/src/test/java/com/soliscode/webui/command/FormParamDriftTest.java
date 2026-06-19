package com.soliscode.webui.command;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Drift guard (Q3 spirit): the shared {@code param-cases} fixture is validated by BOTH this server
 * {@link ParamValidator} and the client field contract (@soliscode/components compileField). If the two
 * ever disagree on a case's verdict, one side drifted from the declaration — this fails. Same JSON, both
 * languages.
 */
class FormParamDriftTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path FIXTURE =
            Path.of("..", "..", "protocol", "swp", "vectors", "forms", "param-cases-v1.json");

    @TestFactory
    Stream<DynamicTest> serverValidatorMatchesTheClientContract() throws IOException {
        final JsonNode root = MAPPER.readTree(Files.readString(FIXTURE));
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode testCase : root.get("cases")) {
            tests.add(DynamicTest.dynamicTest(testCase.get("name").asText(), () -> {
                final String type = testCase.get("type").asText();
                final ParamValidator validator = new ParamValidator("p", fieldType(type),
                        testCase.path("required").asBoolean(false), enumValues(testCase),
                        bound(testCase, "minimum"), bound(testCase, "maximum"));
                final boolean valid = validator.validate(carrier(type, testCase.get("value"))).isEmpty();
                assertEquals(testCase.get("valid").asBoolean(), valid, testCase.get("name").asText());
            }));
        }
        assertFalse(tests.isEmpty(), "no param cases found under " + FIXTURE);
        return tests.stream();
    }

    private static FieldType fieldType(final String type) {
        return switch (type) {
            case "string", "enum" -> FieldType.STRING;
            case "int64" -> FieldType.INT64;
            case "float64" -> FieldType.FLOAT64;
            case "decimal" -> FieldType.DECIMAL;
            case "bool" -> FieldType.BOOL;
            default -> throw new IllegalArgumentException("unmapped fixture type: " + type);
        };
    }

    private static Set<String> enumValues(final JsonNode testCase) {
        final Set<String> values = new LinkedHashSet<>();
        testCase.path("values").forEach(value -> values.add(value.asText()));
        return values;
    }

    private static BigDecimal bound(final JsonNode testCase, final String field) {
        return testCase.has(field) ? new BigDecimal(testCase.get(field).asText()) : null;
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
