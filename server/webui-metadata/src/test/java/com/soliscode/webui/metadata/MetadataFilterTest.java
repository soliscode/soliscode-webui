/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Entitlement-filtered metadata delivery (#68): {@link MetadataFilter} prunes affordances by session roles. */
class MetadataFilterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** #299 (ADR-0048 D2): a pack view's mapping to a forbidden command is dropped; a permitted one kept. */
    private static final String MAPPINGS = """
            { "metadataVersion": "1.23", "app": { "id": "a", "version": "1" },
              "commands": [
                { "id": "cmd.trade", "title": "Trade", "source": "s", "timeoutMs": 1000,
                  "unknownOutcomeGuidance": "g", "requiredRoles": ["trader"] },
                { "id": "cmd.note", "title": "Note", "source": "s", "timeoutMs": 1000,
                  "unknownOutcomeGuidance": "g" } ],
              "panels": [
                { "id": "direct", "title": "Direct",
                  "view": { "type": "probe.ladder", "table": "t", "commands": {
                    "buy": { "command": "cmd.trade", "bind": {} },
                    "note": { "command": "cmd.note", "bind": {} } } } },
                { "id": "nested", "title": "Nested",
                  "layout": { "direction": "row", "children": [
                    { "size": 1, "view": { "type": "probe.ladder", "table": "t" } },
                    { "size": 1, "view": { "type": "probe.ladder", "table": "t", "commands": {
                      "buy": { "command": "cmd.trade", "bind": {} },
                      "note": { "command": "cmd.note", "bind": {} } } } } ] } } ] }
            """;

    /** #282 (ADR-0049): the first run and the event log, per session. */
    private static final String FIRST_RUN = """
            { "metadataVersion": "1.24", "app": { "id": "a", "version": "1" },
              "chrome": { "eventLog": { "requiredRoles": ["support"] } },
              "defaultWorkspace": {
                "panels": ["open", "gated", "other"],
                "links": { "gated": ["open"], "other": ["gated", "open"], "open": [] } },
              "panels": [
                { "id": "open", "title": "Open", "view": { "type": "table", "table": "t" } },
                { "id": "gated", "title": "Gated", "requiredRoles": ["trader"],
                  "view": { "type": "table", "table": "t" } },
                { "id": "other", "title": "Other", "view": { "type": "table", "table": "t" } } ] }
            """;

    private static JsonNode filter(final String json, final Set<String> roles) {
        try {
            return MAPPER.readTree(MetadataFilter.filter(json, roles));
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static List<String> ids(final JsonNode array) {
        final List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.path("id").asText(n.path("name").asText(""))));
        return out;
    }

    private static List<String> names(final JsonNode array) {
        final List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.path("name").asText("")));
        return out;
    }

    @Test
    void prunesPanelsAndActionsBySessionRoles() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p" } ],
                  "panels": [
                    { "id": "panel.open", "title": "Open", "view": { "type": "table", "table": "fixture.t" } },
                    { "id": "panel.gated", "title": "Gated", "requiredRoles": ["trader"],
                      "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [
                    { "name": "a-open", "target": { "openPanel": "panel.open" } },
                    { "name": "a-gated-action", "requiredRoles": ["trader"],
                      "target": { "openPanel": "panel.open" } },
                    { "name": "a-to-gated-panel", "target": { "openPanel": "panel.gated" } } ] }
                """;

        // A no-role user: the gated panel + the role-gated action + the action that only targets the gated
        // panel all disappear; the plain panel + its action survive.
        final JsonNode noRole = filter(json, Set.of());
        assertEquals(List.of("panel.open"), ids(noRole.path("panels")));
        assertEquals(List.of("a-open"), names(noRole.path("actions")));

        // A trader sees everything.
        final JsonNode trader = filter(json, Set.of("trader"));
        assertEquals(List.of("panel.open", "panel.gated"), ids(trader.path("panels")));
        assertEquals(
                List.of("a-open", "a-gated-action", "a-to-gated-panel"), names(trader.path("actions")));
    }

    @Test
    void hidesACommandTargetActionWhenTheTargetCommandIsRoleGated() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "commands": [ { "id": "cmd.trade", "title": "Trade", "source": "s", "timeoutMs": 1000,
                    "unknownOutcomeGuidance": "g", "requiredRoles": ["trader"] } ],
                  "actions": [ { "name": "do-trade", "target": { "command": "cmd.trade" } } ] }
                """;
        // No role → the command is forbidden → its action is hidden (no forbidden button).
        assertEquals(List.of(), names(filter(json, Set.of()).path("actions")));
        assertEquals(List.of("do-trade"), names(filter(json, Set.of("trader")).path("actions")));
    }

    @Test
    void hidesAnIntentActionWhenNoSurvivingPanelHandlesIt() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p" } ],
                  "panels": [ { "id": "panel.chart", "title": "Chart", "requiredRoles": ["trader"],
                    "intents": ["ViewChart"], "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "chart", "target": { "intent": "ViewChart" } } ] }
                """;
        // No role → the only handler panel is pruned → the intent has no handler → the action is hidden.
        assertEquals(List.of(), names(filter(json, Set.of()).path("actions")));
        assertEquals(List.of("chart"), names(filter(json, Set.of("trader")).path("actions")));
    }

    @Test
    void prunesViewActionsOnASingleViewLayoutLeaf() {
        // A panel using `layout: { view: {...} }` (a leaf layout, NOT a split with children) — its view
        // actions must still prune (they escaped the layout traversal before, Codex).
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p" } ],
                  "panels": [ { "id": "p", "title": "P", "layout": { "view": { "type": "table", "table": "fixture.t",
                    "actions": [
                      { "name": "gated", "requiredRoles": ["trader"], "target": { "builtin": "settings" } },
                      { "name": "plain", "target": { "builtin": "settings" } } ] } } } ] }
                """;
        final JsonNode viewActions =
                filter(json, Set.of()).path("panels").get(0).path("layout").path("view").path("actions");
        assertEquals(List.of("plain"), names(viewActions));
        assertEquals(
                List.of("gated", "plain"),
                names(filter(json, Set.of("trader")).path("panels").get(0).path("layout").path("view")
                        .path("actions")));
    }

    @Test
    void dropsMenuItemsForPrunedPanelsAndCollapsesEmptyMenus() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p" } ],
                  "panels": [
                    { "id": "panel.open", "title": "Open", "view": { "type": "table", "table": "fixture.t" } },
                    { "id": "panel.gated", "title": "Gated", "requiredRoles": ["trader"],
                      "view": { "type": "table", "table": "fixture.t" } } ],
                  "menus": [
                    { "id": "m1", "title": "M1", "items": [
                      { "type": "open-panel", "panel": "panel.open" },
                      { "type": "separator" },
                      { "type": "open-panel", "panel": "panel.gated" } ] },
                    { "id": "m2", "title": "M2", "items": [
                      { "type": "open-panel", "panel": "panel.gated" } ] } ] }
                """;
        final JsonNode noRole = filter(json, Set.of());
        final JsonNode menus = noRole.path("menus");
        // m2 (only a pruned-panel item) is dropped entirely; m1 keeps only the open item + drops the now-
        // trailing separator.
        assertEquals(List.of("m1"), ids(menus));
        assertEquals(1, menus.get(0).path("items").size());
        assertEquals("open-panel", menus.get(0).path("items").get(0).path("type").asText());
    }

    @Test
    void anAppGateYieldsAMinimalDocForAnUnentitledUser() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1", "requiredRoles": ["admin"] },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p" } ],
                  "panels": [ { "id": "p", "title": "P", "view": { "type": "table", "table": "fixture.t" } } ],
                  "actions": [ { "name": "x", "target": { "builtin": "settings" } } ] }
                """;
        final JsonNode gated = filter(json, Set.of());
        assertEquals(0, gated.path("panels").size());
        assertEquals(0, gated.path("actions").size());
        assertEquals("a", gated.path("app").path("id").asText()); // still interpreter-valid
        // An admin sees the full app.
        assertEquals(1, filter(json, Set.of("admin")).path("panels").size());
    }

    @Test
    void etagVariesByRoleSetButIsStableForTheSameRoles() {
        final String json =
                """
                { "metadataVersion": "1.0", "app": { "id": "a", "version": "1" },
                  "tables": [ { "id": "fixture.t", "type": "source", "source": "fixture.src",
                      "columns": [ { "id": "k", "type": "string" } ] } ],
                  "dataSources": [ { "id": "fixture.src", "plugin": "p" } ],
                  "panels": [ { "id": "p", "title": "P", "requiredRoles": ["trader"],
                    "view": { "type": "table", "table": "fixture.t" } } ] }
                """;
        final String noRole = MetadataFilter.filter(json, Set.of());
        final String trader = MetadataFilter.filter(json, Set.of("trader"));
        assertNotEquals(MetadataFilter.etag(noRole, Set.of()), MetadataFilter.etag(trader, Set.of("trader")));
        assertEquals(MetadataFilter.etag(trader, Set.of("trader")), MetadataFilter.etag(trader, Set.of("trader")));
        // Role-set order/dupes don't matter.
        assertEquals(MetadataFilter.etag(trader, Set.of("trader")),
                MetadataFilter.etag(trader, new java.util.TreeSet<>(Set.of("trader"))));
    }

    @Test
    void permittedIsEmptyMeansEveryoneAndIntersectionOtherwise() {
        assertTrue(MetadataFilter.permitted(MAPPER.createObjectNode(), Set.of()));
        assertTrue(MetadataFilter.permitted(
                MAPPER.createObjectNode().set("requiredRoles", MAPPER.createArrayNode()), Set.of()));
        final var gated = MAPPER.createObjectNode();
        gated.putArray("requiredRoles").add("trader");
        assertFalse(MetadataFilter.permitted(gated, Set.of("viewer")));
        assertTrue(MetadataFilter.permitted(gated, Set.of("viewer", "trader")));
    }

    /**
     * A delivered definition carries NO {@code sourceOptions} (#217).
     *
     * <p>Asserted for a session whose roles the table DOES permit, because that is the case where the
     * leak would have looked acceptable: role filtering prunes affordances, and by this class's own
     * javadoc the {@code tables[]} section itself is retained — so a permitted table would have shipped
     * the operator's option map to that browser.
     *
     * <p>For {@code SqlPlugin} that value is the operator's SQL statement, and for the Kafka consumer it
     * names internal infrastructure. The client reads the field nowhere, so stripping costs nothing and
     * is the fail-closed answer. <strong>Role-passing does not entitle you to how the data is fetched.</strong>
     */
    @Test
    void sourceOptionsNeverReachTheClientEvenForAPermittedTable() {
        final String json = """
                {
                  "metadataVersion": "1.18",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "md", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "book", "type": "source", "source": "md", "key": [ "sym" ],
                    "requiredRoles": [ "trader" ],
                    "columns": [ { "id": "sym", "type": "string" } ],
                    "sourceOptions": { "query": "select * from positions where desk = 'x'" }
                  } ]
                }
                """;
        final JsonNode permitted = filter(json, Set.of("trader"));
        final JsonNode table = permitted.path("tables").path(0);

        assertEquals("book", table.path("id").asText(), "the table itself is still delivered");
        assertTrue(table.path("sourceOptions").isMissingNode(),
                "sourceOptions is stripped for every session: " + table);
        assertFalse(MetadataFilter.filter(json, Set.of("trader")).contains("positions"),
                "the operator's SQL does not appear anywhere in the delivered document");
    }

    private static List<String> intents(final JsonNode view) {
        final List<String> out = new ArrayList<>();
        view.path("commands").fieldNames().forEachRemaining(out::add);
        return out;
    }

    @Test
    void dropsAPackViewMappingToAForbiddenCommandOnADirectView() {
        assertEquals(List.of("note"), intents(filter(MAPPINGS, Set.of()).path("panels").get(0).path("view")));
        assertEquals(List.of("buy", "note"),
                intents(filter(MAPPINGS, Set.of("trader")).path("panels").get(0).path("view")));
    }

    @Test
    void dropsAPackViewMappingToAForbiddenCommandOnAViewInALayout() {
        final JsonNode noRole = filter(MAPPINGS, Set.of()).path("panels").get(1).path("layout").path("children");
        assertEquals(List.of("note"), intents(noRole.get(1).path("view")));
        final JsonNode trader =
                filter(MAPPINGS, Set.of("trader")).path("panels").get(1).path("layout").path("children");
        assertEquals(List.of("buy", "note"), intents(trader.get(1).path("view")));
    }


    @Test
    void prunesFirstRunPanelsAndLinksTheSessionCannotSee() {
        final JsonNode noRole = filter(FIRST_RUN, Set.of()).path("defaultWorkspace");
        assertEquals("[\"open\",\"other\"]", noRole.path("panels").toString());
        // The pruned sink's entry goes; the pruned source goes from another sink's list.
        assertEquals("{\"other\":[\"open\"],\"open\":[]}", noRole.path("links").toString());
        final JsonNode trader = filter(FIRST_RUN, Set.of("trader")).path("defaultWorkspace");
        assertEquals("[\"open\",\"gated\",\"other\"]", trader.path("panels").toString());
        assertEquals("[\"gated\",\"open\"]", trader.path("links").path("other").toString());
    }

    @Test
    void removesTheEventLogForASessionWithoutItsRole() {
        assertFalse(filter(FIRST_RUN, Set.of()).path("chrome").has("eventLog"));
        assertTrue(filter(FIRST_RUN, Set.of("support")).path("chrome").has("eventLog"));
    }

    @Test
    void theAppGatedSkeletonHasNeitherKey() {
        final String gated = FIRST_RUN.replace(
                "\"version\": \"1\" }", "\"version\": \"1\", \"requiredRoles\": [\"x\"] }");
        final JsonNode doc = filter(gated, Set.of());
        assertFalse(doc.has("defaultWorkspace"));
        assertFalse(doc.has("chrome"));
    }
}
