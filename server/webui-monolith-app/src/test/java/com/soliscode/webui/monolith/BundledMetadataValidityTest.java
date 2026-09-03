package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataValidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every bundled Application Definition the monolith can serve must pass {@link MetadataValidator} — the
 * same gate {@code MetadataRepository.publish} applies at startup, so a shipped file that regresses (e.g.
 * a bad {@code chrome.labelStyle} or a malformed {@code actions[]} target, ADR-0019) fails here fast
 * instead of at boot. Runs without Spring.
 */
class BundledMetadataValidityTest {

    private final MetadataValidator validator = new MetadataValidator();

    @ParameterizedTest
    @ValueSource(strings = {"demo", "demo-system", "dev-harness"})
    void bundledDefinitionValidatesClean(final String name) throws IOException {
        final String json = readResource("/metadata/" + name + ".json");
        final List<MetadataError> errors = validator.validate(json);
        assertTrue(errors.isEmpty(), () -> name + ".json has validation errors: " + errors);
    }

    /**
     * The dev republish endpoint's "v2" is DERIVED from the baseline (#164), so it has no file of its own
     * to validate — but it is still published through the same gate at runtime, and a derivation that
     * produced an invalid document would only fail when someone hit the endpoint. Validate it here, and
     * pin the two deltas that are the whole point of it: the added column and the added panel.
     */
    @Test
    void derivedUpdateDefinitionValidatesCleanAndCarriesBothDeltas() throws IOException {
        final String baseline = readResource("/metadata/dev-harness.json");
        final String derived = MetadataService.bundledUpdateJson(baseline);

        final List<MetadataError> errors = validator.validate(derived);
        assertTrue(errors.isEmpty(), () -> "derived v2 has validation errors: " + errors);

        final JsonNode root = new ObjectMapper().readTree(derived);
        assertEquals("0.2.0", root.path("app").path("version").asText());
        final JsonNode prices = panel(root, "panel.prices");
        final List<String> columns = new ArrayList<>();
        prices.path("view").path("config").path("columns").forEach(c -> columns.add(c.path("ref").asText()));
        assertTrue(columns.contains("lastUpdate"),
                () -> "derived v2 must add the lastUpdate column to panel.prices, got " + columns);
        assertFalse(panel(root, "panel.top-movers").isMissingNode(), "derived v2 must add panel.top-movers");

        // The deltas are ADDITIVE: everything the baseline's prices panel declared is still there. This is
        // the assertion the hand-maintained copy could not make, and its absence is why the copy could
        // quietly start REMOVING every action from the panel that live-readopt.spec re-adopts.
        final JsonNode baselinePrices = panel(new ObjectMapper().readTree(baseline), "panel.prices");
        final List<String> before = new ArrayList<>();
        baselinePrices.path("view").path("config").path("columns").forEach(c -> before.add(c.path("ref").asText()));
        assertEquals(before, columns.subList(0, before.size()), "existing columns must be untouched");
        assertEquals(baselinePrices.path("actions"), prices.path("actions"), "panel actions must be untouched");
        assertEquals(baselinePrices.path("view").path("actions"), prices.path("view").path("actions"),
                "view actions must be untouched");
        assertEquals(baselinePrices.path("view").path("config").path("rowActions"),
                prices.path("view").path("config").path("rowActions"), "row actions must be untouched");
    }

    /** A baseline missing an anchor the derivation edits must FAIL, never silently publish a copy. */
    @Test
    void derivationRefusesABaselineItCannotPatch() {
        assertThrows(IllegalStateException.class,
                () -> MetadataService.bundledUpdateJson("{\"app\":{\"version\":\"0.1.0\"},\"panels\":[]}"));
    }

    private static JsonNode panel(final JsonNode root, final String id) {
        for (final JsonNode panel : root.path("panels")) {
            if (id.equals(panel.path("id").asText())) {
                return panel;
            }
        }
        return MissingNode.getInstance();
    }

    private String readResource(final String path) throws IOException {
        try (InputStream in = getClass().getResourceAsStream(path)) {
            assertNotNull(in, () -> "missing bundled resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
