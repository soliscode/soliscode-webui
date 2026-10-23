package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.ViewTypeCatalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** First-party pack declarations are read from the classpath at boot (#273, ADR-0045 D1). */
class ViewTypeConfigurationTest {

    @Test
    void aDeclarationOnTheClasspathInstallsItsTypes() {
        final ViewTypeCatalog catalog = ViewTypeConfiguration.load("classpath*:view-type-config/ok/packs/*/pack.json");
        assertNotNull(catalog.packType("probe.bars"));
    }

    @Test
    void anInvalidDeclarationFailsTheBootNamingTheFile() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ViewTypeConfiguration.load("classpath*:view-type-config/bad/packs/*/pack.json"));
        assertTrue(e.getMessage().contains("broken/pack.json"), e.getMessage());
    }

    /**
     * The server installs exactly the checked-in first-party packs (ADR-0045 D1, #274). The shell is pinned
     * to the same directory (app-shell packs.test.ts), so the two sets are equal: a pack only the server
     * knew would publish clean and render "No installed panel pack".
     */
    @Test
    void theShippedDeploymentInstallsExactlyTheCheckedInPacks() throws IOException {
        final ObjectMapper mapper = new ObjectMapper();
        final Set<String> checkedIn = new TreeSet<>();
        try (Stream<Path> dirs = Files.list(Path.of("..", "..", "client", "packs"))) {
            for (final Path dir : dirs.filter(Files::isDirectory).toList()) {
                final JsonNode d = mapper.readTree(dir.resolve("pack.json").toFile());
                checkedIn.add(d.path("id").asText() + "@" + d.path("version").asText());
            }
        }
        assertFalse(checkedIn.isEmpty(), "no checked-in packs found");
        final ViewTypeCatalog shipped = new ViewTypeConfiguration().viewTypeCatalog();
        final Set<String> installed = new TreeSet<>();
        for (final String id : shipped.packIds()) {
            installed.add(id + "@" + shipped.pack(id).version());
        }
        assertEquals(checkedIn, installed);
        assertNotNull(shipped.packType("finance.candlestick"));
    }
}
