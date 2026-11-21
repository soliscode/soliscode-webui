/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every example application document publishes, with the packs it is run with (ADR-0046 D5).
 *
 * <p>An example that uses a pack (doc 16 G5's market app) cannot be a bundled document: those are
 * validated at boot against a deployment that may install no pack. It ships as a document FILE under
 * {@code examples/<app>/metadata/}, run with {@code webui.metadata.bundled=file:…} and a packs directory.
 * Nothing at boot checks it before an operator starts it, so this does: against the core types plus every
 * checked-in pack ({@code client/packs/<id>/pack.json}), the packs an example may be run with. The
 * directory is scanned, so a new example is covered without being listed; until one exists, the scan
 * finds none and says so.
 */
final class ExampleDocumentsTest {

    private static final Path REPO = Path.of("..", "..");

    private final MetadataValidator validator = new MetadataValidator();

    @TestFactory
    Stream<DynamicTest> exampleDocumentsPublishWithTheCheckedInPacks() throws IOException {
        final List<Path> documents = new ArrayList<>();
        final List<Path> anyJson = new ArrayList<>();
        final Path examples = REPO.resolve("examples");
        if (Files.isDirectory(examples)) {
            try (Stream<Path> files = Files.walk(examples)) {
                files.filter(f -> f.toString().endsWith(".json") && !inBuildOutput(examples.relativize(f)))
                        .sorted().forEach(f -> {
                            anyJson.add(f);
                            if ("metadata".equals(f.getParent().getFileName().toString())) {
                                documents.add(f);
                            }
                        });
            }
        }
        if (documents.isEmpty()) {
            // Not vacuous: a document put anywhere but examples/<app>/metadata/ would be checked by nothing,
            // so until one exists there, examples/ may hold no JSON at all.
            return Stream.of(DynamicTest.dynamicTest("no example documents yet", () ->
                    assertTrue(anyJson.isEmpty(), () -> "JSON under examples/ outside <app>/metadata/: " + anyJson)));
        }
        final ValidationInputs inputs = new ValidationInputs(Map.of(), checkedInPacks());
        return documents.stream().map(document -> DynamicTest.dynamicTest(String.valueOf(REPO.relativize(document)),
                () -> {
                    final List<MetadataError> errors = validator.validate(Files.readString(document), inputs);
                    assertTrue(errors.isEmpty(), () -> document + " does not publish: " + errors);
                }));
    }

    /** An example's dependencies and build output are not its documents. */
    private static boolean inBuildOutput(final Path relative) {
        for (final Path part : relative) {
            final String name = part.toString();
            if ("node_modules".equals(name) || "target".equals(name) || "dist".equals(name)) {
                return true;
            }
        }
        return false;
    }

    /** The core types plus every checked-in pack: what an example may be run with. */
    private static ViewTypeCatalog checkedInPacks() {
        final ObjectMapper mapper = new ObjectMapper();
        final Map<String, JsonNode> byOrigin = new LinkedHashMap<>();
        try (Stream<Path> dirs = Files.list(REPO.resolve("client").resolve("packs"))) {
            for (final Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                byOrigin.put(dir.toString(), mapper.readTree(dir.resolve("pack.json").toFile()));
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return ViewTypeCatalog.fromDeclarations(byOrigin);
    }
}
