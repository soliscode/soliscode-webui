/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.filesystem;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The reusable plugin TCK against the filesystem source (plugin-spi.md §TCK).
 *
 * <p>The entry that matters here is the scope-refusal one (ADR-0035 slice 8): this is the first plugin
 * to override {@code refuseScope}, so it is the first to owe the suite a pair of refusals that must
 * read identically. They are supplied by this class rather than by the suite because only a source
 * knows what lies outside its own bound.
 */
class FilesystemPluginTckTest extends AbstractDataSourcePluginTck {

    @TempDir
    private Path sandbox;

    @Override
    protected DataSourcePlugin createPlugin() {
        return new FilesystemPlugin();
    }

    @Override
    protected Map<String, String> config() {
        try {
            // A sibling that EXISTS outside the root, so the pair below differs only in whether the
            // outside path is there — which is the state a refusal must not reveal.
            Files.createDirectories(sandbox.resolve("outside"));
            final Path root = Files.createDirectories(sandbox.resolve("root"));
            // POPULATED on purpose. `snapshotRowsAreWellFormed` asserts inside `while (rows.hasNext())`,
            // so an EMPTY root makes every one of its assertions unreachable and the case passes with the
            // plugin deleted — the false coverage this class's old comment was written to refuse. One
            // file and one subdirectory, because the rows differ (`sizeBytes` vs `directory`).
            Files.writeString(root.resolve("a-file.txt"), "tck");
            Files.createDirectories(root.resolve("a-dir"));
            return Map.of(FilesystemPlugin.CONFIG_ROOT, root.toString());
        } catch (final IOException e) {
            throw new IllegalStateException("could not build the TCK sandbox", e);
        }
    }

    /**
     * The directory {@code snapshotRowsAreWellFormed} will actually list is non-empty — asserted, not
     * assumed.
     *
     * <p>The mutation check that proved the snapshot case can fail was a one-time act at implementation
     * time. Without this standing line, a later edit silently restores the vacuous coverage, and this
     * time with no comment left to warn anyone.
     *
     * <p><strong>It resolves {@link #scopeParams()}, not the root.</strong> A first version read
     * {@code root} directly and could not see the knob two methods below it: pointing
     * {@code scopeParams()} at {@code a-dir} — the EMPTY subdirectory {@link #config()} itself creates —
     * left this green while the case it guards iterated zero rows and asserted nothing. A guard has to
     * be able to see the rule's input, and the input here is which directory the case lists.
     *
     * <p>This is per-subclass rather than a non-empty assertion inside the kit, because that is not free:
     * {@code KafkaConsumerPlugin.snapshot} reads a cache its subscribe loop fills, so with no prior
     * subscribe it legitimately returns zero rows and a blanket assertion would redden
     * {@code KafkaConsumerPluginTckTest}.
     */
    @Test
    void theScopedDirectoryIsPopulatedSoTheSnapshotCaseIsNotVacuous() throws IOException {
        final String dir = scopeParams().getString(FilesystemPlugin.PARAM_DIR);
        try (var entries = Files.list(sandbox.resolve("root").resolve(dir))) {
            assertFalse(entries.toList().isEmpty(),
                    "scopeParams() names '" + dir + "', which is empty — snapshotRowsAreWellFormed would "
                            + "iterate zero rows and assert nothing");
        }
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("files", List.of("dir", "name"));
    }

    /**
     * The scope this source is meant to be read with. Its root, which `confine` accepts: relative,
     * resolves, and lands inside the bound. Without it `snapshotRowsAreWellFormed` would ask with no
     * `dir` and this source would refuse it by design.
     */
    @Override
    protected FieldMap scopeParams() {
        return FieldMap.builder().string(FilesystemPlugin.PARAM_DIR, ".").build();
    }

    /**
     * Since #209 this is no longer a knob that does nothing.
     *
     * <p>It used to be: `snapshotRowsAreWellFormed` was gated on `supports(SUBSCRIBE) &&
     * providesSnapshot()` and this plugin declares SNAPSHOT alone, so the one plugin whose whole job is
     * `snapshot` got zero snapshot coverage from the kit. The gate is now `providesSnapshot()` alone and
     * the case asks with `scopeParams()`.
     *
     * <p>`snapshotIsNonEmptyAfterDeliveries` still skips here, and correctly: it streams the data it then
     * asserts on, and this source has no stream. Deeper coverage remains in FilesystemPluginTest, which
     * drives `snapshot` directly.
     */
    @Override
    protected boolean providesSnapshot() {
        return true;
    }

    @Override
    protected List<FieldMap> indistinguishableRefusals() {
        return List.of(
                // Resolves, and lands outside the root.
                FieldMap.builder().string(FilesystemPlugin.PARAM_DIR, "../outside").build(),
                // Does not resolve at all. A caller able to tell these two apart can probe the whole
                // filesystem for existence from outside the bound, one subscribe at a time.
                FieldMap.builder().string(FilesystemPlugin.PARAM_DIR, "../not-a-thing").build());
    }
}
