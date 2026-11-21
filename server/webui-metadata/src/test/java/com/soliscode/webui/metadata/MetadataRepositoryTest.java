/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Publish = validate → persist → activate (doc 07); invalid definitions are rejected. */
class MetadataRepositoryTest {

    private static final ValidationInputs NONE = ValidationInputs.SOURCE_ONLY;

    private static final String VALID =
            """
            { "metadataVersion": "1.0", "app": { "id": "market-app", "version": "1.4.0" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p" } ],
              "panels": [ { "id": "p", "title": "T", "view": { "type": "table", "table": "fixture.t" } } ] }
            """;

    private final MetadataRepository repository = new MetadataRepository();

    @Test
    void publishStoresAndActivatesAValidDefinition() {
        final AppDefinition published = repository.publish(VALID, NONE);
        assertEquals("market-app", published.appId());
        assertEquals("1.4.0", published.version());
        assertFalse(published.etag().isBlank(), "etag should be set");

        final AppDefinition active = repository.active("market-app").orElseThrow();
        assertEquals(published.etag(), active.etag());
        assertEquals(VALID, active.json());
        assertEquals(published, repository.get("market-app", "1.4.0").orElseThrow());
    }

    @Test
    void publishingAnInvalidDefinitionThrowsWithErrors() {
        final MetadataValidationException thrown = assertThrows(MetadataValidationException.class,
                () -> repository.publish("{ \"metadataVersion\": \"1.0\" }", NONE)); // missing app
        assertTrue(thrown.errors().stream().anyMatch(e -> e.path().equals("/app")),
                () -> "expected an /app error but got " + thrown.errors());
        assertTrue(repository.active("market-app").isEmpty(), "nothing should have been stored");
    }

    @Test
    void republishingAVersionWithDifferentContentIsRejected() {
        repository.publish(VALID, NONE);
        final String changed = VALID.replace("\"title\": \"T\"", "\"title\": \"Changed\"");
        final MetadataValidationException thrown = assertThrows(MetadataValidationException.class,
                () -> repository.publish(changed, NONE));
        assertTrue(thrown.errors().stream().anyMatch(e -> e.message().contains("immutable")),
                () -> "expected an immutability error but got " + thrown.errors());
    }

    @Test
    void anIdenticalRepublishIsIdempotent() {
        repository.publish(VALID, NONE);
        assertEquals("1.4.0", repository.publish(VALID, NONE).version()); // same content ⇒ no error
    }

    @Test
    void aChangedDocumentGetsADifferentEtag() {
        final AppDefinition first = repository.publish(VALID, NONE);
        final AppDefinition second = repository.publish(
                VALID.replace("\"version\": \"1.4.0\"", "\"version\": \"1.5.0\""), NONE);
        assertFalse(first.etag().equals(second.etag()), "different content ⇒ different etag");
        assertEquals("1.5.0", repository.active("market-app").orElseThrow().version());
    }
}
