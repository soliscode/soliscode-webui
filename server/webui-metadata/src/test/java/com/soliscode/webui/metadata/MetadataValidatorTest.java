package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Application Definition validator (doc 07 / M3 task 12 AC): a valid definition passes; an
 * invalid-definition corpus is each rejected with a precise, expected error.
 */
class MetadataValidatorTest {

    /** A complete, valid definition exercising sources, source + virtual tables, views, command, menu. */
    private static final String VALID =
            """
            {
              "metadataVersion": "1.0",
              "app": { "id": "market-app", "version": "1.4.0", "requiredRoles": ["trader", "viewer"] },
              "dataSources": [
                { "id": "src.marketdata", "plugin": "soliscode.kafka-consumer" },
                { "id": "src.oms", "plugin": "soliscode.rest" }
              ],
              "tables": [
                { "id": "table.quotes", "type": "source", "source": "src.marketdata", "key": ["symbol"],
                  "columns": [
                    { "id": "symbol", "type": "string" },
                    { "id": "bid", "type": "decimal" },
                    { "id": "ask", "type": "decimal" }
                  ], "requiredRoles": ["viewer"] },
                { "id": "table.summary", "type": "virtual", "key": ["symbol"],
                  "pipeline": [
                    { "op": "filter", "input": "table.quotes", "expr": "bid != 0" },
                    { "op": "derive", "columns": [ { "id": "mid", "type": "decimal", "expr": "(bid+ask)/2" } ] }
                  ], "requiredRoles": ["trader"] }
              ],
              "views": [
                { "id": "view.watchlist", "title": "Watchlist", "panelType": "table",
                  "table": "table.quotes", "requiredRoles": ["viewer"] },
                { "id": "view.order", "title": "Order", "panelType": "form",
                  "config": { "command": "cmd.submit-order" } }
              ],
              "commands": [
                { "id": "cmd.submit-order", "title": "Submit Order", "source": "src.oms", "timeoutMs": 5000,
                  "unknownOutcomeGuidance": "Check the blotter before resubmitting.",
                  "requiredRoles": ["trader"],
                  "params": [
                    { "id": "symbol", "type": "string", "required": true },
                    { "id": "qty", "type": "int64", "required": true }
                  ] }
              ],
              "menus": [
                { "id": "menu.market", "title": "Market", "items": [
                  { "type": "open-view", "view": "view.watchlist" },
                  { "type": "separator" },
                  { "type": "builtin", "action": "settings" }
                ] }
              ]
            }
            """;

    private final MetadataValidator validator = new MetadataValidator();

    @Test
    void aWellFormedDefinitionPasses() {
        assertTrue(validator.validate(VALID).isEmpty(),
                () -> "expected no errors but got " + validator.validate(VALID));
    }

    @Test
    void malformedJsonIsRejected() {
        assertRejected("{ not json", "not valid JSON");
    }

    @Test
    void aBadIdFormatIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "market app!", "version": "1.0.0" } }
                """,
                "not a valid namespaced identifier");
    }

    @Test
    void aDuplicateIdIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "dup", "plugin": "p" } ],
                  "views": [ { "id": "dup", "title": "T", "panelType": "custom" } ] }
                """,
                "duplicate id: dup");
    }

    @Test
    void aViewReferencingAnUnknownTableIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "views": [ { "id": "v", "title": "T", "panelType": "table", "table": "nope" } ] }
                """,
                "unknown table: nope");
    }

    @Test
    void aSourceTableWithAnUnknownDataSourceIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "t", "type": "source", "source": "nope",
                    "columns": [ { "id": "c", "type": "string" } ] } ] }
                """,
                "unknown data source: nope");
    }

    @Test
    void anUnknownColumnTypeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s",
                    "columns": [ { "id": "c", "type": "money" } ] } ] }
                """,
                "unknown column type: money");
    }

    @Test
    void anUnknownPanelTypeIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "views": [ { "id": "v", "title": "T", "panelType": "grid" } ] }
                """,
                "unknown panelType: grid");
    }

    @Test
    void aCommandWithoutFailoverGuidanceIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "commands": [ { "id": "c", "title": "C", "source": "s", "timeoutMs": 1000 } ] }
                """,
                "requires 'unknownOutcomeGuidance'");
    }

    @Test
    void aMenuOpeningAnUnknownViewIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "menus": [ { "id": "m", "items": [ { "type": "open-view", "view": "nope" } ] } ] }
                """,
                "unknown view: nope");
    }

    @Test
    void aCycleInVirtualTablesIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [
                    { "id": "t.a", "type": "virtual", "pipeline": [ { "op": "filter", "input": "t.b" } ] },
                    { "id": "t.b", "type": "virtual", "pipeline": [ { "op": "filter", "input": "t.a" } ] }
                  ] }
                """,
                "cycle in virtual table dependencies");
    }

    @Test
    void aCommandReferencingAnUnknownSourceIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "commands": [ { "id": "c", "title": "C", "source": "nope", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "x" } ] }
                """,
                "unknown data source: nope");
    }

    @Test
    void aNonStringIdIsRejected() {
        assertRejected(
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "views": [ { "id": true, "title": "T", "panelType": "custom" } ] }
                """,
                "id must be a string");
    }

    private void assertRejected(final String json, final String expected) {
        final List<MetadataError> errors = validator.validate(json);
        assertFalse(errors.isEmpty(), "expected validation errors");
        assertTrue(errors.stream().anyMatch(e -> e.message().contains(expected)),
                () -> "expected an error containing \"" + expected + "\" but got " + errors);
    }
}
