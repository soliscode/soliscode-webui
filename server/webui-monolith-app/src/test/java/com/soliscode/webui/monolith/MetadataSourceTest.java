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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where {@code webui.metadata.bundled} may point (#218).
 *
 * <p>It used to be classpath-only, so the property could name a resource inside the monolith jar and
 * nothing else — and a plugin jar is isolated, so an application supplying its own panels had no way to
 * supply its own definition short of rebuilding the monolith.
 *
 * <p>Both forms are covered, because the classpath form is the default and every existing profile relies
 * on it: a change that only added the file form and quietly broke the other would pass a test of the new
 * thing alone.
 */
final class MetadataSourceTest {

    @Test
    void aBarePathStillReadsFromTheClasspath() {
        assertTrue(MetadataService.read("/metadata/demo.json").contains("\"app\""),
                "the default form is unchanged");
    }

    @Test
    void aFilePrefixReadsFromTheFilesystem(@TempDir final Path dir) throws IOException {
        final Path definition = Files.writeString(dir.resolve("app.json"), "{\"app\":{\"id\":\"mine\"}}");

        assertTrue(MetadataService.read("file:" + definition).contains("\"mine\""),
                "an application's own definition, from outside the jar");
    }

    /**
     * A named-but-missing file FAILS rather than falling back to the bundled definition.
     *
     * <p>An operator who named a file meant it, and quietly serving different panels is a worse outcome
     * than not starting — the server would look healthy while showing someone else's UI.
     */
    @Test
    void aMissingFileFailsAndNamesThePath(@TempDir final Path dir) {
        final Path missing = dir.resolve("not-there.json");

        final IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> MetadataService.read("file:" + missing));

        assertTrue(failure.getMessage().contains(missing.toAbsolutePath().toString()),
                "the message names the path an operator has to fix: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("webui.metadata.bundled"),
                "and the property that pointed at it: " + failure.getMessage());
    }

    /** A directory is not a definition, and reading one would fail much later and less clearly. */
    @Test
    void aDirectoryIsRejectedLikeAMissingFile(@TempDir final Path dir) {
        assertThrows(IllegalStateException.class, () -> MetadataService.read("file:" + dir));
    }
}
