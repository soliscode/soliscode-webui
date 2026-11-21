/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.metadata.MetadataValidationException;
import com.soliscode.webui.metadata.ViewTypeCatalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The publish-time semantic gate for virtual tables (#45): a definition whose virtual-table pipeline is
 * type-broken is rejected at publish, BEFORE the atomic activation, so the previously active version stays.
 * Structural validity is the validator's job (tested there); this checks the CEL/type gate specifically.
 */
class MetadataServiceVirtualTableGateTest {

    /** The core view types, no pack: what a bundled document may use (ADR-0046 D5). */
    private static final ViewTypeCatalog SHIPPED = ViewTypeCatalog.CORE;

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
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY, SHIPPED);
        service.publishAndNotify(definition("1.0.0", VALID_PIPELINE));
        assertTrue(service.active("gate-app").isPresent(), "the valid definition activated");
        assertEquals("1.0.0", service.active("gate-app").orElseThrow().version());
    }

    @Test
    void rejectsATypeBrokenVirtualTableAndKeepsThePriorActiveVersion() {
        final MetadataService service =
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY, SHIPPED);
        service.publishAndNotify(definition("1.0.0", VALID_PIPELINE)); // establish an active baseline

        // A non-boolean filter passes structural validation but fails the CEL/type gate.
        final String broken = definition("2.0.0",
                "{ \"op\": \"filter\", \"input\": \"table.quotes\", \"expr\": \"bid\" }");
        assertThrows(MetadataValidationException.class, () -> service.publishAndNotify(broken));

        // The broken publish was rejected BEFORE activation — the prior version is still in force.
        assertEquals("1.0.0", service.active("gate-app").orElseThrow().version(),
                "a rejected semantic publish must not change the active version");
    }

    /**
     * The gate still REFUSES after #188 made the parser record refusals instead of throwing.
     *
     * <p>The half that must not regress: isolating the parser without reading {@code refusals()}
     * here would turn a refused catalog into a clean publish — which is exactly the fail-open #193
     * describes, created rather than fixed. Mutation: delete the refusals check in
     * {@code validateVirtualTables} and this fails.
     */
    @Test
    void refusesEveryBrokenVirtualTableInOnePassAndStillBlocksThePublish() {
        final MetadataService service =
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY, SHIPPED);
        service.publishAndNotify(definition("1.0.0", VALID_PIPELINE));

        // TWO broken virtual tables: a non-boolean filter, and a key its pipeline cannot produce.
        // Before per-table isolation only the first was ever reported, so an author fixed them one
        // publish at a time — learning about the next only after fixing the last.
        final String twoBroken = definition("3.0.0",
                "{ \"op\": \"filter\", \"input\": \"table.quotes\", \"expr\": \"bid\" }")
                .replace("\"panels\":", "\"_panels\":")
                .replace("{ \"id\": \"table.summary\"",
                        "{ \"id\": \"table.second\", \"type\": \"virtual\", \"key\": [\"nope\"],"
                        + " \"pipeline\": [ { \"op\": \"filter\", \"input\": \"table.quotes\","
                        + " \"expr\": \"bid != 0.0\" } ] },\n    { \"id\": \"table.summary\"")
                .replace("\"_panels\":", "\"panels\":");

        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> service.publishAndNotify(twoBroken));

        assertTrue(refused.getMessage().contains("table.summary"),
                "the first broken table must be named: " + refused.getMessage());
        assertTrue(refused.getMessage().contains("table.second"),
                "...AND the second, which is what per-table isolation buys an author: "
                        + refused.getMessage());
        assertEquals("1.0.0", service.active("gate-app").orElseThrow().version(),
                "and the publish is still blocked — the prior version stays in force");
    }

    @Test
    void publishBundledFailsFastOnABrokenBundledVirtualTable() {
        // A bundled definition with a type-broken virtual table fails @PostConstruct (app startup), like a
        // structurally invalid one — the gate runs before `instance` is published, so nothing is activated.
        final MetadataService service =
                new MetadataService("/metadata/broken-vtable.json", SUBJECT_ONLY, SHIPPED);
        assertThrows(MetadataValidationException.class, service::publishBundled);
    }

    @Test
    void deferMalformedJsonToTheStructuralValidator() {
        // The gate returns early on unparseable JSON; the structural validator inside publish still rejects
        // it — malformed JSON is never silently accepted.
        final MetadataService service =
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY, SHIPPED);
        assertThrows(MetadataValidationException.class, () -> service.publishAndNotify("{ not json"));
    }

    /**
     * A chart bound to a VIRTUAL table is checked against the table's compiled schema at publish
     * (#272, ADR-0045 D6). {@code table.summary}'s output has {@code mid}; a chart naming {@code spread}
     * passes the validator on the document alone (the schema is not in it) and is refused only because
     * {@code publishAndNotify} hands the compiled schemas to the repository. Mutation: publish with
     * {@code ValidationInputs.SOURCE_ONLY} instead, and this goes green-on-publish, i.e. red here.
     */
    @Test
    void refusesAChartBoundToAColumnTheVirtualTableDoesNotHave() {
        final MetadataService service =
                new MetadataService("/metadata/dev-harness.json", SUBJECT_ONLY, SHIPPED);
        final String chart = definition("1.0.0", VALID_PIPELINE).replace(
                "\"view\": { \"type\": \"table\", \"table\": \"table.quotes\" } } ]",
                "\"view\": { \"type\": \"table\", \"table\": \"table.quotes\" } },"
                        + " { \"id\": \"panel.mid\", \"title\": \"Mid\", \"view\": { \"type\": \"chart\","
                        + " \"table\": \"table.summary\", \"config\": { \"chartType\": \"bar\","
                        + " \"xAxis\": { \"column\": \"mid\", \"type\": \"value\" },"
                        + " \"series\": [ { \"id\": \"s\", \"column\": \"COLUMN\" } ] } } } ]");
        assertTrue(chart.contains("panel.mid"), "the test document did not get its chart panel");

        service.publishAndNotify(chart.replace("COLUMN", "mid"));
        assertEquals("1.0.0", service.active("gate-app").orElseThrow().version());

        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> service.publishAndNotify(chart.replace("COLUMN", "spread").replace("1.0.0", "2.0.0")));
        assertTrue(refused.getMessage().contains("unknown column: spread"), refused.getMessage());
    }
}
