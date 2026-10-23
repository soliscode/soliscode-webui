package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.metadata.ViewTypeCatalog;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    void theShippedDeploymentInstallsNoPackYet() {
        // S3 ships the mechanism, not a pack: finance arrives in #274. Until a first-party declaration is
        // on the classpath, a pack-typed view must be refused, not published clean and left unrendered.
        assertNull(new ViewTypeConfiguration().viewTypeCatalog().packType("probe.bars"));
        assertTrue(new ViewTypeConfiguration().viewTypeCatalog().packIds().isEmpty());
    }
}
