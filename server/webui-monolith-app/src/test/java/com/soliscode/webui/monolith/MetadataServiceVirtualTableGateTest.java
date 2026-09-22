package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.metadata.MetadataValidationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The publish-time semantic gate for virtual tables (#45): a definition whose virtual-table pipeline is
 * type-broken is rejected at publish, BEFORE the atomic activation, so the previously active version stays.
 * Structural validity is the validator's job (tested there); this checks the CEL/type gate specifically.
 */
class MetadataServiceVirtualTableGateTest {

    /** The shipped capability at its default binding. */
    private static final SessionClaims SUBJECT_ONLY =
            new SessionClaims.SubjectOnly(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM);

    // A well-typed pipeline: a boolean filter, then a decimal derive from a double expression.
    private static final String VALID_PIPELINE = """
            { "op": "filter", "input": "table.quotes", "expr": "bid != 0.0" },
            { "op": "derive", "columns": [ {"id":"mid","type":"decimal","expr":"(bid + ask) / 2.0"} ] }""";

    /** A structurally-valid definition with one virtual table whose pipeline is {@code pipeline}. */
    private static String definition(final String version, final String pipeline) {
        return """
            { "metadataVersion": "1.0",
              "app": { "id": "gate-app", "version": "%s", "requiredRoles": ["trader", "viewer"] },
              "dataSources": [ { "id": "src.md", "plugin": "soliscode.kafka-consumer" } ],
              "tables": [
                { "id": "table.quotes", "type": "source", "source": "src.md", "key": ["symbol"],
                  "columns": [ {"id":"symbol","type":"string"}, {"id":"bid","type":"decimal"},
                               {"id":"ask","type":"decimal"} ], "requiredRoles": ["viewer"] },
                { "id": "table.summary", "type": "virtual", "key": ["symbol"],
                  "pipeline": [ %s ], "requiredRoles": ["trader"] }
              ],
              "panels": [ { "id": "panel.watchlist", "title": "Watchlist", "requiredRoles": ["viewer"],
                "view": { "type": "table", "table": "table.quotes" } } ]
            }
            """.formatted(version, pipeline);
    }

    @Test
    void publishesADefinitionWhoseVirtualTableTypeChecks() {
        final MetadataService service =
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY);
        service.publishAndNotify(definition("1.0.0", VALID_PIPELINE));
        assertTrue(service.active("gate-app").isPresent(), "the valid definition activated");
        assertEquals("1.0.0", service.active("gate-app").orElseThrow().version());
    }

    @Test
    void rejectsATypeBrokenVirtualTableAndKeepsThePriorActiveVersion() {
        final MetadataService service =
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY);
        service.publishAndNotify(definition("1.0.0", VALID_PIPELINE)); // establish an active baseline

        // A non-boolean filter passes structural validation but fails the CEL/type gate.
        final String broken = definition("2.0.0",
                "{ \"op\": \"filter\", \"input\": \"table.quotes\", \"expr\": \"bid\" }");
        assertThrows(MetadataValidationException.class, () -> service.publishAndNotify(broken));

        // The broken publish was rejected BEFORE activation — the prior version is still in force.
        assertEquals("1.0.0", service.active("gate-app").orElseThrow().version(),
                "a rejected semantic publish must not change the active version");
    }

    @Test
    void publishBundledFailsFastOnABrokenBundledVirtualTable() {
        // A bundled definition with a type-broken virtual table fails @PostConstruct (app startup), like a
        // structurally invalid one — the gate runs before `instance` is published, so nothing is activated.
        final MetadataService service =
                new MetadataService("/metadata/broken-vtable.json", SUBJECT_ONLY);
        assertThrows(MetadataValidationException.class, service::publishBundled);
    }

    @Test
    void deferMalformedJsonToTheStructuralValidator() {
        // The gate returns early on unparseable JSON; the structural validator inside publish still rejects
        // it — malformed JSON is never silently accepted.
        final MetadataService service =
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY);
        assertThrows(MetadataValidationException.class, () -> service.publishAndNotify("{ not json"));
    }
}
