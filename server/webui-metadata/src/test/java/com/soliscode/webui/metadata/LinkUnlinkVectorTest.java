/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of ADR-0050's {@code onUnlink} rules (#314): every case in
 * {@code metadata/vectors/link-unlink/} is fed to {@link MetadataValidator}, asserting its {@code server}
 * expectation. The TS {@code link-unlink-vectors.test.ts} runs the SAME cases against their
 * {@code client} expectation.
 *
 * <p>The halves pin different contracts on purpose: publish REFUSES a misplaced or over-limit
 * {@code keep}; the client reads anything but an accepted {@code keep} as {@code clear}, and leaves the
 * count limits to publish. A case's {@code packs} form the view-type catalog, so a pack view validates.
 */
final class LinkUnlinkVectorTest {

    private static final Path FILE = Path.of("..", "..", "metadata", "vectors", "link-unlink", "cases.json");

    private final ObjectMapper mapper = new ObjectMapper();

    @TestFactory
    Stream<DynamicTest> linkUnlinkVectors() throws Exception {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode vector : mapper.readTree(Files.readString(FILE)).get("cases")) {
            tests.add(testFor(vector));
        }
        // A corpus that silently finds nothing would let every assertion below vacuously never run.
        assertFalse(tests.isEmpty(), "no link-unlink vectors found in " + FILE);
        return tests.stream();
    }

    private DynamicTest testFor(final JsonNode vector) {
        final String name = vector.path("name").asText();
        return DynamicTest.dynamicTest(name, () -> {
            final List<PackDeclaration> packs = new ArrayList<>();
            for (final JsonNode declaration : vector.path("packs")) {
                packs.add(PackDeclaration.parse(declaration).declaration());
            }
            final List<MetadataError> errors = new MetadataValidator().validate(
                    vector.get("metadata").toString(), new ValidationInputs(Map.of(), new ViewTypeCatalog(packs)));
            final JsonNode server = vector.path("server");
            assertFalse(server.isMissingNode(), () -> name + ": every case must carry a 'server' expectation");
            if (server.path("valid").asBoolean()) {
                assertTrue(errors.isEmpty(), () -> name + ": expected valid but got " + errors);
                return;
            }
            assertFalse(errors.isEmpty(), () -> name + ": expected validation errors");
            for (final JsonNode want : server.path("errorsContain")) {
                final String needle = want.asText();
                assertTrue(errors.stream().anyMatch(e -> e.message().contains(needle)),
                        () -> name + ": expected an error containing \"" + needle + "\" but got " + errors);
            }
        });
    }
}
