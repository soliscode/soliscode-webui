/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The index the server emits is exactly the shared fixture's (metadata/vectors/packs/index.json), which
 * the client's index parser reads: one shape, pinned for both languages (#275).
 */
class PacksIndexShapeTest {

    private static final Path FIXTURE = Path.of("..", "..", "metadata", "vectors", "packs", "index.json");

    @TempDir
    Path dir;

    @Test
    void theControllerEmitsTheFixturesIndex() throws IOException {
        PackFixture.install(dir, "probe", "1.0.0");
        final Path broken = PackFixture.install(dir, "broken", "1.0.0");
        Files.writeString(broken.resolve("pack-index.json"),
                "{ \"bundle\": \"broken-abc123.js\", \"version\": \"0.9.0\" }");
        final OperatorPacks packs = OperatorPacks.read(dir.toString());
        final PacksController controller = new PacksController(packs);

        final ObjectMapper mapper = new ObjectMapper();
        final JsonNode emitted = mapper.readTree(controller.index().getBody());
        final JsonNode expected = mapper.readTree(FIXTURE.toFile()).path("index");
        // Directory order is sorted, the fixture lists probe first: compare per entry by id.
        // Exactly the fixture's top-level keys: `firstParty` went with the compiled-in model (ADR-0046 D5).
        assertEquals(PackFixture.fieldNames(expected), PackFixture.fieldNames(emitted));
        assertEquals(2, emitted.path("operator").size());
        for (final JsonNode want : expected.path("operator")) {
            final String id = want.path("declaration").path("id").asText();
            JsonNode got = null;
            for (final JsonNode e : emitted.path("operator")) {
                if (id.equals(e.path("declaration").path("id").asText())) {
                    got = e;
                }
            }
            assertEquals(want, got, id);
        }
    }
}
