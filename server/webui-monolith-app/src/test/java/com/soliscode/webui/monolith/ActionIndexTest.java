/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server-side action index (ADR-0029 §7/§8, #148 slices 6–7): does this id name anything at all in
 * the definition this session is entitled to see, and — since slice 7 — what does it TARGET?
 */
class ActionIndexTest {

    private static final String DEFINITION = """
            {
              "app": { "id": "a" },
              "actions": [ { "name": "new-order" } ],
              "panels": [
                {
                  "id": "panel.blotter",
                  "actions": [ { "name": "refresh" } ],
                  "view": {
                    "id": "grid",
                    "actions": [ { "name": "cancel-order" } ],
                    "config": { "rowActions": [ { "name": "cancel-order" }, { "name": "set-venue" } ] }
                  }
                }
              ]
            }
            """;

    private static final String TARGETS = """
            {
              "app": { "id": "a" },
              "commands": [ { "id": "cmd.order", "source": "oms" } ],
              "actions": [ { "name": "new-order", "target": { "command": "cmd.order" } } ],
              "panels": [
                {
                  "id": "p",
                  "actions": [ { "name": "open", "target": { "openPanel": "panel.blotter" } } ],
                  "view": {
                    "id": "grid",
                    "actions": [
                      { "name": "settings", "target": { "builtin": "settings" } },
                      { "name": "view-order", "target": { "intent": "ViewOrder" } },
                      { "name": "dark", "state": { "setting": "theme.dark" } }
                    ]
                  }
                }
              ]
            }
            """;

    @Test
    void indexesEveryScope() {
        final ActionIndex index = ActionIndex.of(DEFINITION);
        assertTrue(index.contains("global:#new-order"));
        assertTrue(index.contains("panel:panel.blotter#refresh"));
        assertTrue(index.contains("view:panel.blotter/grid#cancel-order"));
        assertTrue(index.contains("row:panel.blotter/grid#set-venue"));
    }

    // ---- Target kinds: the routing half (ADR-0029 §8, slice 7) ----------------------------------


    @Test
    void readsEachTargetKindAndCarriesTheCommandIdForACommand() {
        final ActionIndex index = ActionIndex.of(TARGETS);

        assertEquals(ActionIndex.TargetKind.COMMAND, index.entry("global:#new-order").kind());
        assertEquals("cmd.order", index.entry("global:#new-order").commandId());
        // ...and the command's SOURCE, from this same document. Routing reads it here rather than
        // looking the command up again later, because the later lookup is against whatever is active
        // by then — and a republish in between would point the action at a different plugin.
        assertEquals("oms", index.entry("global:#new-order").sourceId());
        assertEquals(ActionIndex.TargetKind.OPEN_PANEL, index.entry("panel:p#open").kind());
        assertEquals(ActionIndex.TargetKind.BUILTIN, index.entry("view:p/grid#settings").kind());
        assertEquals(ActionIndex.TargetKind.INTENT, index.entry("view:p/grid#view-order").kind());
        // A settings-backed toggle declares NO target at all — a real shape the schema allows, not a
        // malformed document. It is still a real action; it simply has nothing to route to.
        assertEquals(ActionIndex.TargetKind.NONE, index.entry("view:p/grid#dark").kind());
    }

    @Test
    void aCommandIdIsNeverNullEvenForANonCommandTarget() {
        // Routing reads this field. Empty rather than null so a caller that forgets to check the kind
        // gets "no such command", not a NullPointerException three layers away.
        for (final String id : ActionIndex.of(TARGETS).ids()) {
            assertNotNull(ActionIndex.of(TARGETS).entry(id).commandId(), id);
        }
        assertEquals("", ActionIndex.of(TARGETS).entry("panel:p#open").commandId());
    }

    @Test
    void anActionTargetingACommandThisDocumentDoesNotDeclareCarriesNoSource() {
        // Publish validation rejects an unknown command reference, so this is a document that never
        // shipped — but the index must not invent a source for it either.
        final ActionIndex index = ActionIndex.of("""
                { "app": { "id": "a" },
                  "actions": [ { "name": "orphan", "target": { "command": "cmd.gone" } } ] }
                """);

        assertEquals("cmd.gone", index.entry("global:#orphan").commandId());
        assertEquals("", index.entry("global:#orphan").sourceId());
    }

    @Test
    void anIdThatNamesNothingHasNoEntry() {
        assertNull(ActionIndex.of(TARGETS).entry("global:#nope"));
    }

    @Test
    void aViewActionAndARowActionWithTheSameNameAreDifferentEntries() {
        // The whole reason the scope kind is in the id. Both are declared above with the name
        // `cancel-order` under the same panel and view, and they are two actions.
        final ActionIndex index = ActionIndex.of(DEFINITION);
        assertTrue(index.contains("view:panel.blotter/grid#cancel-order"));
        assertTrue(index.contains("row:panel.blotter/grid#cancel-order"));
        assertEquals(5, index.size());
    }

    @Test
    void doesNotContainWhatTheDocumentDoesNotDeclare() {
        final ActionIndex index = ActionIndex.of(DEFINITION);
        assertFalse(index.contains("global:#nope"));
        assertFalse(index.contains("panel:panel.other#refresh"));
        assertFalse(index.contains("view:panel.blotter/other#cancel-order"));
        assertFalse(index.contains("cancel-order")); // a bare name is not an id
    }

    @Test
    void omitsAnActionWhoseNameCannotBeSpelledUnambiguously() {
        // Until action names are identifiers by schema (1.9), one carrying a delimiter would produce
        // an id that parses back as something else — so it is simply not addressable. `format` refuses
        // it and it never enters the index, which is the transitional half of that rule.
        final ActionIndex index = ActionIndex.of("""
                { "app": { "id": "a" }, "actions": [ { "name": "can#cel" }, { "name": "ok" } ] }
                """);
        assertEquals(1, index.size());
        assertTrue(index.contains("global:#ok"));
    }

    @Test
    void indexesViewsNestedInASplitLayout() {
        final ActionIndex index = ActionIndex.of("""
                {
                  "app": { "id": "a" },
                  "panels": [ { "id": "p", "layout": { "children": [
                      { "view": { "id": "left", "actions": [ { "name": "a1" } ] } },
                      { "children": [ { "view": { "id": "deep", "actions": [ { "name": "a2" } ] } } ] }
                  ] } } ]
                }
                """);
        assertTrue(index.contains("view:p/left#a1"));
        assertTrue(index.contains("view:p/deep#a2"), "a view nested two splits down is still addressable");
    }

    @Test
    void doesNotGuessADefaultedViewId() {
        // The client numbers an id-less view `view0`, `view1`, … in document order. An index that
        // reconstructed that sequence would be a second implementation of it — one that agrees until a
        // nested split makes it disagree, and then resolves an id to the WRONG view. Not addressable
        // is the safe answer, and the fix is one word in the document.
        final ActionIndex index = ActionIndex.of("""
                { "app": { "id": "a" },
                  "panels": [ { "id": "p", "view": { "actions": [ { "name": "a1" } ] } } ] }
                """);
        assertFalse(index.contains("view:p/view0#a1"));
        assertEquals(0, index.size());
    }

    @Test
    void forRolesHidesAnActionThePrincipalIsNotEntitledTo() {
        // The entitlement half, and it needs a ROLE-GATED document to be visible at all: under the
        // profile the integration tests run with, the session's roles see everything, so filtered and
        // unfiltered are the same string and swapping one for the other changes nothing. That is
        // precisely how the bypass survived review — invisible exactly where it was checked.
        final String definition = """
                {
                  "app": { "id": "a" },
                  "panels": [ { "id": "p", "view": { "id": "v", "actions": [
                      { "name": "open" },
                      { "name": "privileged", "requiredRoles": ["admin"] }
                  ] } } ]
                }
                """;
        final ActionIndex asAdmin = ActionIndex.forRoles(definition, Set.of("admin"));
        assertTrue(asAdmin.contains("view:p/v#privileged"));
        assertTrue(asAdmin.contains("view:p/v#open"));

        final ActionIndex asUser = ActionIndex.forRoles(definition, Set.of("trader"));
        assertTrue(asUser.contains("view:p/v#open"));
        assertFalse(asUser.contains("view:p/v#privileged"),
                "an action this principal cannot see must not be resolvable");
    }

    @Test
    void anUnparseableDefinitionIndexesNothingRatherThanThrowing() {
        assertEquals(0, ActionIndex.of("not json").size());
        assertEquals(0, ActionIndex.empty().size());
    }
}
