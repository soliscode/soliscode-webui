/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A first-run link counts only the linking rules the CLIENT keeps (ADR-0049, #315): a rule whose type
 * is not a string, or is in the framework's {@code chrome.} namespace, carries nothing there, so a link
 * whose source emits only such a rule is refused as carrying nothing.
 */
final class FirstRunLinkTypesTest {

    /** {@code src} emits {@code emitType}; {@code sink} consumes {@code fdc3.instrument}; sink follows src. */
    private static List<String> errors(final String emitType) {
        return new MetadataValidator().validate("""
                { "metadataVersion": "1.24", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s1", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [
                    { "id": "src", "title": "src", "view": { "type": "table", "table": "t",
                      "linking": { "emits": [ { "trigger": "selection", "type": %s, "fields": { "id.ticker": "sym" } },
                                              { "trigger": "selection", "type": "fdc3.instrument",
                                                "fields": { "id.ticker": 1 } } ] } } },
                    { "id": "sink", "title": "sink", "view": { "type": "table", "table": "t",
                      "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe",
                        "fields": { "sym": "id.ticker" } } ] } } } ],
                  "defaultWorkspace": { "panels": ["src", "sink"], "links": { "sink": ["src"] } } }
                """.formatted(emitType)).stream().map(e -> e.path() + ": " + e.message()).toList();
    }

    @Test
    void aLinkWhoseSourceEmitsOnlyRulesTheClientDropsCarriesNothing() {
        // The second emit rule names the right type but maps a number, which the client drops too.
        for (final String type : List.of("5", "\"chrome.focus\"", "\"\"")) {
            final List<String> errors = errors(type);
            assertTrue(errors.contains("/defaultWorkspace/links/sink/0: 'src' emits nothing 'sink' consumes: the link"
                    + " would carry nothing"), () -> type + " → " + errors);
        }
    }

    @Test
    void aLinkWhoseSourceEmitsAKeptRuleOfTheSinksTypeCarries() {
        final List<String> errors = errors("\"fdc3.instrument\"");
        assertTrue(errors.stream().noneMatch(e -> e.contains("emits nothing")), errors::toString);
    }
}
