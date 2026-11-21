/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No production code may validate a document WITHOUT the virtual-table schemas (ADR-0045 D6, #272).
 *
 * <p>{@link ValidationInputs#SOURCE_ONLY} and the one-argument {@code MetadataValidator.validate} skip the
 * virtual-table chart checks. They exist for tests. A main-source caller would publish documents those
 * checks never saw, and nothing else would notice, so this scans every server module's main sources:
 * the only main code that may touch the validator is the repository, which must pass its inputs through.
 */
class ValidationInputsUsageTest {

    private static final Path SERVER = Path.of("..");

    private static List<Path> mainSources() {
        try (Stream<Path> files = Files.walk(SERVER)) {
            return files.filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> f.toString().replace('\\', '/').contains("/src/main/java/"))
                    .toList();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void onlyTheRepositoryValidatesAndItPassesItsInputs() {
        final List<Path> sources = mainSources();
        assertTrue(sources.size() > 100, "scanned too few main sources: " + sources.size());
        final List<String> callers = sources.stream()
                .filter(f -> read(f).contains("new MetadataValidator("))
                .map(f -> f.getFileName().toString())
                .toList();
        assertEquals(List.of("MetadataRepository.java"), callers,
                "main code other than the repository constructs a validator (validate needs no instance otherwise)");
        final Path repository = sources.stream()
                .filter(f -> f.getFileName().toString().equals("MetadataRepository.java"))
                .findFirst().orElseThrow();
        assertTrue(read(repository).contains("validator.validate(json, inputs)"),
                "the repository must validate with the inputs its caller passed");
    }

    @Test
    void noMainSourceUsesSourceOnly() {
        final List<String> users = mainSources().stream()
                .filter(f -> !f.getFileName().toString().equals("ValidationInputs.java"))
                .filter(f -> !f.getFileName().toString().equals("MetadataValidator.java"))
                .filter(f -> read(f).contains("SOURCE_ONLY"))
                .map(f -> f.getFileName().toString())
                .toList();
        assertEquals(List.of(), users, "SOURCE_ONLY is for tests; a production publish must carry schemas");
    }
}
