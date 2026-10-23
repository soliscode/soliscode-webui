package com.soliscode.webui.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The first-party pack declarations, read by path from {@code client/packs/*}/pack.json (ADR-0045 D6).
 *
 * <p>{@code webui-metadata} cannot see the monolith's classpath copy of them, and a bundled document that
 * names {@code finance.candlestick} must still validate here. Test-only, like {@link ValidationInputs#SOURCE_ONLY}.
 */
final class CheckedInPacks {

    /** No virtual schemas, and the core types plus every checked-in pack. */
    static final ValidationInputs SOURCE_ONLY = new ValidationInputs(Map.of(), catalog());

    private CheckedInPacks() {
    }

    static ViewTypeCatalog catalog() {
        final ObjectMapper mapper = new ObjectMapper();
        final Map<String, JsonNode> byOrigin = new LinkedHashMap<>();
        try (Stream<Path> dirs = Files.list(Path.of("..", "..", "client", "packs"))) {
            for (final Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                byOrigin.put(dir.toString(), mapper.readTree(dir.resolve("pack.json").toFile()));
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return ViewTypeCatalog.fromDeclarations(byOrigin);
    }
}
