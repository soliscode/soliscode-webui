/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol.codec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Shared codec vector runner — the Java half of the cross-language contract
 * (modules/protocol.md, "Shared test-vector suite"). The Vitest runner in
 * {@code @soliscode/protocol} executes the same files; neither codec may drift.
 */
final class CodecVectorTest {

    private static final Path VECTOR_DIR = Path.of("..", "..", "protocol", "swp", "vectors", "codec");

    private final ObjectMapper mapper = new ObjectMapper();
    private final SwpCodec codec = new SwpCodec();

    @TestFactory
    Stream<DynamicTest> codecVectors() throws Exception {
        final List<DynamicTest> tests = new ArrayList<>();
        try (Stream<Path> files = Files.list(VECTOR_DIR)) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
                final JsonNode doc = mapper.readTree(Files.readString(file));
                for (final JsonNode vector : doc.get("vectors")) {
                    tests.addAll(testsFor(vector));
                }
            }
        }
        assertFalse(tests.isEmpty(), "no vectors found under " + VECTOR_DIR);
        return tests.stream();
    }

    private List<DynamicTest> testsFor(final JsonNode vector) {
        final String name = vector.get("name").asText();
        final String encoding = vector.get("encoding").asText();
        // The vector frame description IS the canonical JSON envelope — decodeJson loads it.
        final SwpFrame frame = codec.decodeJson(vector.get("frame").toString());

        if ("proto".equals(encoding)) {
            final String pinned = vector.get("bytesB64").asText();
            return List.of(
                    DynamicTest.dynamicTest(name + ": encodes to pinned bytes", () -> {
                        assertFalse(pinned.isEmpty(), "bytesB64 missing — pin via TS runner first");
                        final String actual =
                                Base64.getEncoder().encodeToString(codec.encodeProto(frame));
                        assertEquals(pinned, actual);
                    }),
                    DynamicTest.dynamicTest(name + ": decodes pinned bytes to the frame", () -> {
                        final SwpFrame decoded =
                                codec.decodeProto(Base64.getDecoder().decode(pinned));
                        assertEquals(codec.encodeJson(frame), codec.encodeJson(decoded));
                    }));
        }
        // Forward-compat vectors: json carries unknown fields (ignored on decode);
        // re-encoding must produce decodedJson instead.
        final String pinnedJson = vector.get("json").asText();
        final String canonical =
                vector.has("decodedJson") ? vector.get("decodedJson").asText() : pinnedJson;
        return List.of(
                DynamicTest.dynamicTest(name + ": encodes to canonical JSON", () ->
                        assertEquals(canonical, codec.encodeJson(frame))),
                DynamicTest.dynamicTest(name + ": decodes JSON to the canonical frame", () ->
                        assertEquals(canonical, codec.encodeJson(codec.decodeJson(pinnedJson)))));
    }
}
