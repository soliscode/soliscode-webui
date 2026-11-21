/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of ADR-0032's reserved-context-namespace contract (#176 slice 1): every case in
 * {@code metadata/vectors/link-events/} is fed to {@link MetadataValidator}, asserting the shared
 * {@code server} expectation. The TS {@code link-events-vectors.test.ts} runs the SAME cases against
 * their {@code client} expectation — neither side may drift from the corpus.
 *
 * The two halves pin DIFFERENT contracts on purpose, which is why one corpus serves both rather than
 * each side owning a test. The server REJECTS a {@code chrome.}-prefixed {@code contextTypes[]}
 * entry at publish; the client has no publish step and historically accepted any non-empty type, so
 * its half is a DROP from the interpreted model — a narrower contract, and the one that still holds
 * for a document written before this gate existed.
 */
final class LinkEventsVectorTest {

    private static final Path VECTOR_DIR = Path.of("..", "..", "metadata", "vectors", "link-events");

    private final ObjectMapper mapper = new ObjectMapper();
    private final MetadataValidator validator = new MetadataValidator();

    @TestFactory
    Stream<DynamicTest> linkEventVectors() throws Exception {
        final List<DynamicTest> tests = new ArrayList<>();
        try (Stream<Path> files = Files.list(VECTOR_DIR)) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
                final JsonNode doc = mapper.readTree(Files.readString(file));
                for (final JsonNode vector : doc.get("cases")) {
                    tests.add(testFor(vector));
                }
            }
        }
        // A vector suite that silently finds nothing is the "check that cannot fail" shape: every
        // per-case assertion below would vacuously never run.
        assertFalse(tests.isEmpty(), "no link-event vectors found under " + VECTOR_DIR);
        return tests.stream();
    }

    private DynamicTest testFor(final JsonNode vector) {
        final String name = vector.path("name").asText();
        return DynamicTest.dynamicTest(name, () -> {
            final List<MetadataError> errors = validator.validate(vector.get("metadata").toString());
            final JsonNode server = vector.path("server");
            // A MISSING `server` key must fail loudly rather than fall through: `asBoolean()` on a
            // missing node is false, so the case would silently assert "invalid" — and this corpus's
            // whole premise is that the two languages pin DIFFERENT contracts, so a future
            // client-only case would fail here for a reason that has nothing to do with it. The
            // TS half deliberately SKIPS a case with no `client` key; the asymmetry is intended.
            assertFalse(server.isMissingNode(),
                    () -> name + ": every case must carry a 'server' expectation");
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
