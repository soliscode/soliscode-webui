package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataValidator;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every bundled Application Definition the monolith can serve must pass {@link MetadataValidator} — the
 * same gate {@code MetadataRepository.publish} applies at startup, so a shipped file that regresses (e.g.
 * a bad {@code chrome.labelStyle} or a malformed {@code actions[]} target, ADR-0019) fails here fast
 * instead of at boot. Runs without Spring.
 */
class BundledMetadataValidityTest {

    private final MetadataValidator validator = new MetadataValidator();

    @ParameterizedTest
    @ValueSource(strings = {"demo", "demo-system", "dev-harness", "dev-harness-v2"})
    void bundledDefinitionValidatesClean(final String name) throws IOException {
        final String json = readResource("/metadata/" + name + ".json");
        final List<MetadataError> errors = validator.validate(json);
        assertTrue(errors.isEmpty(), () -> name + ".json has validation errors: " + errors);
    }

    private String readResource(final String path) throws IOException {
        try (InputStream in = getClass().getResourceAsStream(path)) {
            assertNotNull(in, () -> "missing bundled resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
