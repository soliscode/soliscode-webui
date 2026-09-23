package com.soliscode.webui.datasource.filesystem;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;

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
            return Map.of(FilesystemPlugin.CONFIG_ROOT,
                    Files.createDirectories(sandbox.resolve("root")).toString());
        } catch (final IOException e) {
            throw new IllegalStateException("could not build the TCK sandbox", e);
        }
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("files", List.of("dir", "name"));
    }

    // `providesSnapshot()` is deliberately NOT overridden, although this plugin's whole job is
    // `snapshot`. The suite's two snapshot cases are gated on `supports(SUBSCRIBE) && providesSnapshot()`
    // and this plugin declares SNAPSHOT alone, so the override would have been a knob that does
    // nothing — a claim of coverage that does not exist, which is worse than the gap. (They would not
    // pass anyway: `snapshotRowsAreWellFormed` asks with no `dir`, which this source refuses by
    // design.) The gap is covered by FilesystemPluginTest, which drives `snapshot` directly.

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
