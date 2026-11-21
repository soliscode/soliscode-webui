/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TreeViewInstanceTest {

    private MaterializedTable table;
    private WindowModel model;

    private static RecordKey k(final String id) {
        return RecordKey.of(id);
    }

    private static FieldMap node(final String name, final String parent) {
        return FieldMap.builder().string("name", name).string("parent", parent).build();
    }

    private static void upsert(final MaterializedTable table, final String key, final FieldMap fields) {
        table.apply(new RecordDelta.Upsert(k(key), fields));
    }

    private long depth(final RecordKey key) {
        return (long) model.fieldsOf(key).getLong(TreeViewInstance.DEPTH_FIELD);
    }

    private boolean hasChildren(final RecordKey key) {
        return (Boolean) model.fieldsOf(key).get(TreeViewInstance.HAS_CHILDREN_FIELD);
    }

    /** A small forest: r1 → (c1 → g1, c2); r2 (leaf). */
    private void seedForest() {
        upsert(table, "r1", node("root-a", ""));
        upsert(table, "r2", node("root-b", ""));
        upsert(table, "c2", node("child-2", "r1"));
        upsert(table, "c1", node("child-1", "r1"));
        upsert(table, "g1", node("grand-1", "c1"));
    }

    @BeforeEach
    void setUp() {
        table = new MaterializedTable("t");
        model = new WindowModel();
    }

    private TreeViewInstance tree(final Set<RecordKey> expanded) {
        return table.createTreeView("parent", List.of(SortKey.asc("name")), expanded, Viewport.of(0, 50), model);
    }

    @Test
    void collapsedShowsOnlyRootsInSortOrderWithDepthAndExpandability() {
        tree(Set.of());
        seedForest();
        assertEquals(List.of(k("r1"), k("r2")), model.keys()); // roots only, sorted by name
        assertEquals(2, model.total());
        assertEquals(0, depth(k("r1")));
        assertTrue(hasChildren(k("r1"))); // r1 has children (collapsed)
        assertFalse(hasChildren(k("r2"))); // r2 is a leaf
    }

    @Test
    void expandingARootRevealsItsChildrenPreOrderAtDepthOne() {
        tree(Set.of(k("r1")));
        seedForest();
        // DFS: r1, then its children sorted by name (c1, c2), then r2.
        assertEquals(List.of(k("r1"), k("c1"), k("c2"), k("r2")), model.keys());
        assertEquals(4, model.total());
        assertEquals(1, depth(k("c1")));
        assertTrue(hasChildren(k("c1"))); // c1 has g1
        assertFalse(hasChildren(k("c2")));
    }

    @Test
    void expandingNestedRevealsGrandchildAtDepthTwo() {
        tree(Set.of(k("r1"), k("c1")));
        seedForest();
        assertEquals(List.of(k("r1"), k("c1"), k("g1"), k("c2"), k("r2")), model.keys());
        assertEquals(2, depth(k("g1")));
    }

    @Test
    void collapsingAParentExcludesItsSubtreeFromMembership() {
        final TreeViewInstance view = tree(Set.of(k("r1"), k("c1")));
        seedForest();
        assertEquals(5, model.total());
        view.updateExpanded(Set.of(k("r1"))); // collapse c1
        assertEquals(List.of(k("r1"), k("c1"), k("c2"), k("r2")), model.keys());
        assertEquals(4, model.total());
        assertEquals(4, view.membershipSize());
    }

    @Test
    void updateSortReordersSiblingsButKeepsTreeShape() {
        final TreeViewInstance view = tree(Set.of(k("r1")));
        seedForest();
        view.updateSort(List.of(SortKey.desc("name")));
        // roots desc: r2, r1; r1's children desc: c2, c1.
        assertEquals(List.of(k("r2"), k("r1"), k("c2"), k("c1")), model.keys());
    }

    @Test
    void applyUpdateSetsSortAndExpandInOneStep() {
        final TreeViewInstance view = tree(Set.of()); // collapsed, name ASC
        seedForest();
        assertEquals(List.of(k("r1"), k("r2")), model.keys());
        // A full-state SUBSCRIBE_UPDATE applied atomically: switch to name DESC AND expand r1 + c1.
        // (A tree view ignores the filter argument — tree+filter is rejected at SUBSCRIBE.)
        view.applyUpdate(List.of(SortKey.desc("name")), RowFilter.all(), Set.of(k("r1"), k("c1")));
        // roots desc (r2, r1); r1's children desc (c2, c1); c1 expanded → g1.
        assertEquals(List.of(k("r2"), k("r1"), k("c2"), k("c1"), k("g1")), model.keys());
        assertEquals(5, model.total());
        assertEquals(2, depth(k("g1")));
    }

    @Test
    void addingAChildFlipsHasChildrenAndAppearsWhenExpanded() {
        tree(Set.of(k("r1"), k("c2")));
        seedForest();
        assertFalse(hasChildren(k("c2")));
        upsert(table, "c2a", node("child-2a", "c2")); // give c2 a child
        assertTrue(hasChildren(k("c2")));
        assertEquals(2, depth(k("c2a")));
    }

    @Test
    void aDanglingParentReferenceIsTreatedAsARoot() {
        tree(Set.of());
        upsert(table, "orphan", node("z", "no-such-parent"));
        assertEquals(List.of(k("orphan")), model.keys()); // shown as a root
        assertEquals(0, depth(k("orphan")));
    }

    @Test
    void viewportWindowsTheFlattenedTree() {
        final TreeViewInstance view = table.createTreeView("parent", List.of(SortKey.asc("name")),
                Set.of(k("r1"), k("c1")), Viewport.of(1, 2), model);
        seedForest();
        // Full DFS = [r1, c1, g1, c2, r2]; window [1,3) = c1, g1.
        assertEquals(List.of(k("c1"), k("g1")), model.keys());
        assertEquals(5, model.total()); // total reflects full membership, not the window
        view.setViewport(Viewport.of(3, 2)); // window [3,5) = c2, r2
        assertEquals(List.of(k("c2"), k("r2")), model.keys());
    }

    @Test
    void aRootlessCycleStillSurfacesItsRowsRatherThanDroppingThem() {
        tree(Set.of());
        // a → b → a: every node has a valid parent, so there is no root. The rows must still appear
        // (as roots) instead of vanishing, and flattening must terminate.
        upsert(table, "a", node("a", "b"));
        upsert(table, "b", node("b", "a"));
        assertEquals(2, model.total());
        assertTrue(model.keys().contains(k("a")));
        assertTrue(model.keys().contains(k("b")));
    }

    @Test
    void aDeeplyNestedExpandedChainDoesNotOverflowTheStack() {
        final int depthCount = 20_000;
        final java.util.Set<RecordKey> allExpanded = new java.util.HashSet<>();
        // Seed the table BEFORE attaching the view, so it flattens once (not once per upsert).
        for (int i = 0; i < depthCount; i++) {
            upsert(table, "n" + i, node(String.format("%06d", i), i == 0 ? "" : "n" + (i - 1)));
            allExpanded.add(k("n" + i));
        }
        final TreeViewInstance view = table.createTreeView("parent", List.of(SortKey.asc("name")),
                allExpanded, Viewport.of(0, 5), model);
        assertEquals(depthCount, view.membershipSize()); // a 20k-deep chain flattened, no StackOverflowError
        assertEquals(List.of(k("n0"), k("n1"), k("n2"), k("n3"), k("n4")), model.keys());
        assertEquals(4, depth(k("n4")));
    }

    @Test
    void deletingAParentRepromotesNothingButDropsItsCollapsedSubtree() {
        final TreeViewInstance view = tree(Set.of(k("r1")));
        seedForest();
        table.apply(new RecordDelta.Delete(k("c1"))); // c1 had a (collapsed) child g1
        // g1's parent c1 is gone → g1 becomes a dangling-parent root; c1 removed.
        assertTrue(model.keys().contains(k("g1")));
        assertEquals(0, depth(k("g1")));
        assertFalse(model.keys().contains(k("c1")));
        assertEquals(4, view.membershipSize()); // r1, c2, r2, g1(now root)
    }
}
