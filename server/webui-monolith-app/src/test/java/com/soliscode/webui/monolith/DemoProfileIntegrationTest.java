package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.metadata.AppDefinition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code demo} profile swaps the bundled Application Definition to {@code demo.json} (via the
 * {@code webui.metadata.bundled} property) without disturbing the default dev-harness app. Proves the
 * demo app becomes active and that its order command compiles into the catalog (so it is routable).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({ "dev", "demo" })
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class DemoProfileIntegrationTest {

    @Test
    void servesTheDemoAppWithARoutableOrderCommand() {
        final MetadataService metadata = MetadataService.instance();
        assertNotNull(metadata, "metadata service not started");
        assertEquals("demo", metadata.activeAppId(), "demo profile should make the demo app active");

        final AppDefinition def = metadata.active("demo").orElseThrow();
        assertEquals("demo", def.appId());
        assertTrue(def.json().contains("view.watchlist"), "demo views present");
        assertTrue(def.json().contains("Market Data"), "column group present");

        // The order command compiles from the active (demo) definition → routable.
        final CommandCatalog catalog = CommandCatalog.compile(def);
        assertTrue(catalog.find("cmd.order").isPresent(), "cmd.order should be routable under the demo app");
    }
}
