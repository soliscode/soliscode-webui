/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every bundled app definition publishes cleanly against the CURRENT validator.
 *
 * <p>Added with ADR-0029 slice 2, which moves {@code dev-harness.json} to metadataVersion 1.9 while
 * slice 3 still owes 1.9 its remaining rules. The two breaking slices share one version, so for the
 * length of one MR a 1.9 document valid under slice 2 may be rejected by slice 3 — a residue the ADR
 * accepts and bounds by promising the repo never holds such a document. A promise about the repo is
 * exactly the kind a test can keep, and nothing else kept it: the monolith validates virtual tables at
 * startup and the rest only on publish, so a bundled document could go stale and the first thing to
 * notice would be an e2e run, or a user.
 */
final class BundledDocumentsTest {

    private static final Path METADATA_DIR =
            Path.of("..", "webui-monolith-app", "src", "main", "resources", "metadata");

    private final MetadataValidator validator = new MetadataValidator();

    @TestFactory
    Stream<DynamicTest> bundledDocumentsPublish() throws Exception {
        final List<Path> documents;
        try (Stream<Path> files = Files.list(METADATA_DIR)) {
            documents = files.filter(f -> f.toString().endsWith(".json")).sorted().toList();
        }
        assertFalse(documents.isEmpty(), "no bundled documents found under " + METADATA_DIR);
        return documents.stream().map(document -> DynamicTest.dynamicTest(
                String.valueOf(document.getFileName()), () -> {
                    // With NO pack installed: a bundled document is validated at boot, and a deployment may
                    // install none, so one naming a pack type is a server that will not start (ADR-0046 D5).
                    final List<MetadataError> errors = validator.validate(Files.readString(document),
                            new ValidationInputs(Map.of(), ViewTypeCatalog.CORE));
                    assertTrue(errors.isEmpty(), () -> document.getFileName() + " does not publish: " + errors);
                }));
    }
}
