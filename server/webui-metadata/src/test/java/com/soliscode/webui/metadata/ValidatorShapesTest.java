/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shapes of the {@code dialogs} block, a view's {@code linking} block and an intent target's {@code context}
 * that the shared dialogs, link and actions vectors leave untaken: null meaning absent, a non-object refused,
 * and the unknown-table rule {@code linking} applies only to view types that do not report it themselves.
 * Each pins the error's path and message.
 */
final class ValidatorShapesTest {

    private final MetadataValidator validator = new MetadataValidator();

    private List<String> errors(final String json) {
        return validator.validate(json).stream().map(e -> e.path() + ": " + e.message()).toList();
    }

    /** A 1.0 document whose top level also carries {@code extra}. */
    private List<String> withTopLevel(final String extra) {
        return errors("{ \"metadataVersion\": \"1.0\", \"app\": { \"id\": \"a\", \"version\": \"1\" }" + extra + " }");
    }

    /** A 1.12 document over table {@code t} whose one panel holds {@code view}. */
    private List<String> withView(final String view) {
        return errors("""
                { "metadataVersion": "1.12", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["k"],
                    "columns": [ { "id": "k", "type": "string" } ] } ],
                  "panels": [ { "id": "p", "title": "P", "view": %s } ] }
                """.formatted(view));
    }

    @Test
    void aNullDialogsBlockAndANullEntryAreAbsent() {
        assertEquals(List.of(), withTopLevel(", \"dialogs\": null"));
        assertEquals(List.of(), withTopLevel(", \"dialogs\": { \"dialog.sc-settings\": null }"));
    }

    @Test
    void aDialogsBlockThatIsNotAnObjectIsRefused() {
        assertEquals(List.of("/dialogs: dialogs must be an object"), withTopLevel(", \"dialogs\": 5"));
    }

    @Test
    void anEmptyPresentationsListIsRefused() {
        assertEquals(List.of("/dialogs/dialog.sc-settings/presentations: presentations must be a non-empty array"),
                withTopLevel(", \"dialogs\": { \"dialog.sc-settings\": { \"presentations\": [] } }"));
    }

    @Test
    void aNullLinkingBlockIsAbsentAndANonObjectOneIsRefused() {
        assertEquals(List.of(), withView("{ \"type\": \"table\", \"table\": \"t\", \"linking\": null }"));
        assertEquals(List.of("/panels/0/view/linking: linking must be an object"),
                withView("{ \"type\": \"table\", \"table\": \"t\", \"linking\": 5 }"));
    }

    @Test
    void aTableOrChartViewReportsItsOwnUnknownTableAndLinkingDoesNotRepeatIt() {
        for (final String view : List.of("{ \"type\": \"table\", \"table\": \"nope\", \"linking\": {} }",
                "{ \"type\": \"chart\", \"table\": \"nope\", \"config\": { \"chartType\": \"line\","
                        + " \"xAxis\": { \"column\": \"k\" }, \"series\": [] }, \"linking\": {} }")) {
            final List<String> errors = withView(view);
            assertTrue(errors.contains("/panels/0/view/table: unknown table: nope"), () -> String.valueOf(errors));
            assertTrue(errors.stream().noneMatch(e -> e.contains("linking references")), () -> String.valueOf(errors));
        }
    }

    @Test
    void anotherViewTypeOverAnUnknownTableIsToldByLinking() {
        final List<String> errors = withView("{ \"type\": \"record\", \"table\": \"nope\","
                + " \"params\": { \"pk\": { \"scopes\": \"k\" } }, \"linking\": {} }");
        assertTrue(errors.contains("/panels/0/view/linking: linking references unknown table: nope"),
                () -> String.valueOf(errors));
    }

    @Test
    void anIntentContextMustBeAnObjectWithAStringType() {
        final String doc = """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "panels": [ { "id": "p", "title": "P", "intents": ["go"],
                    "view": { "type": "table", "table": "" } } ],
                  "actions": [ { "name": "a", "target": { "intent": "go", "context": %s } } ] }
                """;
        final List<String> notObject = errors(doc.formatted("5"));
        assertTrue(notObject.contains("/actions/0/target/context: intent context must be a JSON object"),
                notObject::toString);
        final List<String> noType = errors(doc.formatted("{ \"type\": 5 }"));
        assertTrue(noType.contains("/actions/0/target/context/type: intent context requires a non-empty string 'type'"),
                noType::toString);
    }
}
