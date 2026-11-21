/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/** Writes operator pack directories for the {@code webui.packs.dir} tests (#275). */
final class PackFixture {

    private PackFixture() {
    }

    /** A minimal valid declaration with one rows-mode type, {@code <id>.list}. */
    static String declaration(final String id, final String version) {
        return """
                { "id": "%s", "version": "%s", "contract": 1,
                  "viewTypes": [ { "name": "list", "title": "List",
                    "data": { "mode": "rows", "window": 100 },
                    "slots": { "label": { "types": ["string"], "required": true } } } ] }
                """.formatted(id, version);
    }

    /** {@code <dir>/<id>/} with its declaration, a bundle and a pack-index naming it. */
    static Path install(final Path dir, final String id, final String version) throws IOException {
        final Path pack = Files.createDirectories(dir.resolve(id));
        Files.writeString(pack.resolve("pack.json"), declaration(id, version));
        Files.writeString(pack.resolve(id + "-abc123.js"), "export default {};\n");
        Files.writeString(pack.resolve("pack-index.json"),
                "{ \"bundle\": \"" + id + "-abc123.js\", \"version\": \"" + version + "\" }");
        return pack;
    }

    /** A JSON object's top-level keys, in order. */
    static List<String> fieldNames(final JsonNode node) {
        final List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
