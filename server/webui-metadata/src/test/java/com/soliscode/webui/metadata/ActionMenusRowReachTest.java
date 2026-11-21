/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which row menus an inherited {@code placement: "context"} action reaches (ADR-0029 §5): a global one
 * reaches every view's, a panel one only its own panel's views', a view one only its own view's. Pinned
 * through the row-menu flatness rule, which reports each row menu a multi-segment path reaches.
 */
final class ActionMenusRowReachTest {

    @Test
    void aContextActionReachesTheRowMenusOfItsOwnScopeOnly() {
        final String doc = """
                { "metadataVersion": "1.9", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["k"],
                    "columns": [ { "id": "k", "type": "string" } ] } ],
                  "actions": [ { "name": "g", "label": "G", "placement": "context", "menuLocation": "G/A",
                    "target": { "builtin": "settings" } } ],
                  "panels": [
                    { "id": "p1", "title": "P1",
                      "actions": [ { "name": "p", "label": "P", "placement": "context", "menuLocation": "P/A",
                        "target": { "builtin": "settings" } } ],
                      "view": { "id": "v1", "type": "table", "table": "t",
                        "actions": [ { "name": "v", "label": "V", "placement": "context", "menuLocation": "V/A",
                          "target": { "builtin": "settings" } } ] } },
                    { "id": "p2", "title": "P2", "view": { "id": "v2", "type": "table", "table": "t" } } ] }
                """;
        final List<String> rowMenu = new MetadataValidator().validate(doc).stream()
                .filter(e -> e.message().contains("row menu of"))
                .map(e -> e.path() + " @ " + e.message().replaceAll(".*row menu of (\\S+) .*", "$1"))
                .sorted().toList();

        assertEquals(List.of(
                "/actions/0/menuLocation @ /panels/p1/views/v1",
                "/actions/0/menuLocation @ /panels/p2/views/v2",
                "/panels/0/actions/0/menuLocation @ /panels/p1/views/v1",
                "/panels/0/view/actions/0/menuLocation @ /panels/p1/views/v1"), rowMenu);
    }
}
