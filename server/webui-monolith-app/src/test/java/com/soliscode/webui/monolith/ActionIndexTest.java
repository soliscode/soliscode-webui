package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server-side action index (ADR-0029 §7, #148 slice 6) — membership only: does this id name
 * anything at all, in the definition this session is entitled to see?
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

    @Test
    void indexesEveryScope() {
        final ActionIndex index = ActionIndex.of(DEFINITION);
        assertTrue(index.contains("global:#new-order"));
        assertTrue(index.contains("panel:panel.blotter#refresh"));
        assertTrue(index.contains("view:panel.blotter/grid#cancel-order"));
        assertTrue(index.contains("row:panel.blotter/grid#set-venue"));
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
    void anUnparseableDefinitionIndexesNothingRatherThanThrowing() {
        assertEquals(0, ActionIndex.of("not json").size());
        assertEquals(0, ActionIndex.empty().size());
    }
}
