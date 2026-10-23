package com.soliscode.webui.metadata;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-language setting-value drift fixture (#271, ADR-0045 D6/D7). The SAME
 * {@code metadata/vectors/setting-values/setting-values.json} the TypeScript
 * {@code setting-values.vectors.test.ts} runs against the client's {@code valueMatchesDeclaration} is
 * read here against {@link SettingValues}, so the publish check of a {@code settings[]} default and the
 * client's value rule cannot drift. The contract is accept/reject parity only.
 */
class SettingValuesVectorTest {

    private static final Path VECTOR_FILE =
            Path.of("../../metadata/vectors/setting-values/setting-values.json");

    private record ValueCase(String name, JsonNode declaration, JsonNode value, boolean accept) { }

    private static List<ValueCase> load() {
        try {
            final JsonNode doc = new ObjectMapper().readTree(Files.readString(VECTOR_FILE));
            final List<ValueCase> cases = new ArrayList<>();
            for (final JsonNode c : doc.path("cases")) {
                cases.add(new ValueCase(c.path("name").asText(), c.path("declaration"), c.get("value"),
                        c.path("accept").asBoolean(false)));
            }
            return cases;
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read the shared setting-value vectors at " + VECTOR_FILE, e);
        }
    }

    @TestFactory
    Stream<DynamicTest> settingValueVectors() {
        return load().stream().map(c -> DynamicTest.dynamicTest(c.name(), () ->
                assertEquals(c.accept(), SettingValues.matches(c.declaration(), c.value()),
                        () -> "expected " + (c.accept() ? "ACCEPT" : "REJECT") + ": " + c.name())));
    }

    /** An empty or truncated fixture must fail loudly rather than pass vacuously. */
    @Test
    void theFixtureIsActuallyPopulated() {
        final List<ValueCase> cases = load();
        assertTrue(cases.size() > 50, "expected the full vector set, got " + cases.size());
        assertTrue(cases.stream().anyMatch(ValueCase::accept), "no accept cases");
        assertTrue(cases.stream().anyMatch(c -> !c.accept()), "no reject cases");
        // A missing "value" key would read as Java null and silently test NullNode instead.
        assertTrue(cases.stream().allMatch(c -> c.value() != null), "a case has no 'value'");
    }

    @Test
    void typesOutsideTheRuleAreNotAccepted() {
        final ObjectMapper m = new ObjectMapper();
        assertFalse(SettingValues.matches(m.createObjectNode().put("type", "soundRef"), m.valueToTree("a.mp3")));
        assertFalse(SettingValues.matches(m.createObjectNode().put("type", "action"), m.valueToTree(true)));
        assertFalse(SettingValues.matches(m.createObjectNode(), null));
    }
}
