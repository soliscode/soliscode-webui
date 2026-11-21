/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataValidator;
import com.soliscode.webui.metadata.ViewTypeCatalog;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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

    /**
     * The view types a bundled document may use: the CORE ones only. A bundled document is validated at boot,
     * and a deployment may install no pack, so one naming a pack type is a server that will not start
     * (ADR-0046 D5). `BundledDocumentsTest` (webui-metadata) pins the same rule.
     */
    private static final ViewTypeCatalog SHIPPED = ViewTypeCatalog.CORE;

    private final MetadataValidator validator = new MetadataValidator();

    /** Every bundled document, by directory: a new one is covered without being listed. */
    static Stream<String> bundled() throws IOException {
        try (Stream<Path> files = Files.list(Path.of("src", "main", "resources", "metadata"))) {
            final List<String> names = files.map(f -> f.getFileName().toString())
                    .filter(n -> n.endsWith(".json")).map(n -> n.substring(0, n.length() - ".json".length()))
                    .sorted().toList();
            assertFalse(names.isEmpty(), "no bundled documents found");
            return names.stream();
        }
    }

    @ParameterizedTest
    @MethodSource("bundled")
    void bundledDefinitionValidatesClean(final String name) throws IOException {
        final String json = readResource("/metadata/" + name + ".json");
        // With the compiled virtual-table schemas, exactly as MetadataService publishes it (#272): a
        // chart bound to a virtual table is checked here, not only at boot.
        final List<MetadataError> errors =
                validator.validate(json, MetadataService.validateVirtualTables(json, SHIPPED));
        assertTrue(errors.isEmpty(), () -> name + ".json has validation errors: " + errors);
    }

    /**
     * ...and passes the VIRTUAL parse, which the validator cannot reach.
     *
     * <p>`MetadataValidator` lives in a module that cannot see `VirtualTableSpecParser`, so the check
     * above covers only one of the two gates a bundled document meets at boot. The other was covered
     * by three unrelated accidents — one profile booted by the default test contexts, one by its own
     * profile test, one parsed directly by a derived-tables test — which is not the same as being
     * covered by a list: a document added beside the others would get half the gate
     * automatically and the other half only if someone remembered.
     *
     * <p>It matters more than an ordinary regression because of WHO consumes the failure. A bundled
     * document is validated from a `@PostConstruct`, so a refusal there is not a publish error — the
     * Spring context fails and the monolith does not start (ADR-0035 §7). Every rule that can refuse a
     * param declaration is therefore one edit away from a server that will not boot, and this is the
     * test that says so before the edit ships.
     */
    @ParameterizedTest
    @MethodSource("bundled")
    void bundledDefinitionPassesTheVirtualParse(final String name) throws IOException {
        final String json = readResource("/metadata/" + name + ".json");
        assertDoesNotThrow(() -> VirtualTableSpecParser.parse(new ObjectMapper().readTree(json)),
                () -> name + ".json fails the virtual parse, which at boot is a server that will"
                        + " not start rather than a publish error");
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

        final List<MetadataError> errors =
                validator.validate(derived, MetadataService.validateVirtualTables(derived, SHIPPED));
        assertTrue(errors.isEmpty(), () -> "derived v2 has validation errors: " + errors);

        final JsonNode root = new ObjectMapper().readTree(derived);
        assertEquals("0.2.0", root.path("app").path("version").asText(), "0.1.0 baseline → 0.2.0");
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
        // EXACTLY one added column, and one the baseline did not already have. `contains` above would
        // stay green if the baseline absorbed `lastUpdate` and the derivation appended a duplicate — a
        // document that validates, publishes, and renders the column twice.
        assertFalse(before.contains("lastUpdate"),
                "the baseline already declares lastUpdate — the derivation would now duplicate it");
        assertEquals(before.size() + 1, columns.size(), () -> "exactly one added column, got " + columns);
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

    /**
     * The derived version is the baseline's minor, BUMPED — not a constant.
     *
     * Published versions are immutable, so a constant that a future baseline bump reached would turn the
     * republish into a no-op (or a conflict) and leave `live-readopt.spec` asserting adoption of nothing.
     * Two-part versions are covered because the rule reads only `major.minor`.
     */
    @ParameterizedTest
    @CsvSource({"0.1.0, 0.2.0", "1.9.3, 1.10.0", "2.0, 2.1.0", "0.9.0, 0.10.0"})
    void derivedVersionBumpsTheBaselinesMinor(final String baseline, final String expected)
            throws IOException {
        final JsonNode derived = new ObjectMapper()
                .readTree(MetadataService.bundledUpdateJson(syntheticBaseline(baseline)));
        assertEquals(expected, derived.path("app").path("version").asText());
    }

    /** A baseline whose version cannot be read is an anchor failure like any other, not a silent 0.1.0. */
    @ParameterizedTest
    @ValueSource(strings = {"", "v1.2", "1", "beta"})
    void derivationRefusesABaselineWithNoReadableVersion(final String version) {
        assertThrows(IllegalStateException.class,
                () -> MetadataService.bundledUpdateJson(syntheticBaseline(version)));
    }

    /** The smallest document the derivation will patch: the anchors it edits, and nothing else. */
    private static String syntheticBaseline(final String version) {
        return "{\"app\":{\"id\":\"harness\",\"version\":\"" + version + "\"},"
                + "\"panels\":[{\"id\":\"panel.prices\",\"view\":{\"config\":{\"columns\":[]}}}]}";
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
