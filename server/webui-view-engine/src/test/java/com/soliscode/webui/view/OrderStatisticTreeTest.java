/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderStatisticTreeTest {

    @Test
    void selectRangeContainsAndBounds() {
        final OrderStatisticTree<Integer> tree = new OrderStatisticTree<>(Comparator.naturalOrder());
        for (final int v : new int[] {5, 3, 8, 1, 4, 7, 9, 2, 6}) {
            tree.insert(v);
        }
        assertEquals(9, tree.size());
        assertEquals(1, tree.select(0));
        assertEquals(9, tree.select(8));
        assertEquals(List.of(3, 4, 5), tree.range(2, 5));
        assertTrue(tree.contains(7));
        assertFalse(tree.contains(100));
        assertThrows(IndexOutOfBoundsException.class, () -> tree.select(9));
        assertThrows(IndexOutOfBoundsException.class, () -> tree.select(-1));

        tree.insert(5);
        assertEquals(9, tree.size(), "equal-comparing insert is a no-op");
        tree.delete(1000);
        assertEquals(9, tree.size(), "deleting a missing value is a no-op");
    }

    @Test
    void rankCountsElementsStrictlyLessThan() {
        final OrderStatisticTree<Integer> tree = new OrderStatisticTree<>(Comparator.naturalOrder());
        for (final int v : new int[] {5, 3, 8, 1, 4}) {
            tree.insert(v);
        }
        // sorted: 1, 3, 4, 5, 8
        assertEquals(0, tree.rank(1), "rank of the smallest present");
        assertEquals(2, tree.rank(4), "rank of a present middle value");
        assertEquals(4, tree.rank(8), "rank of the largest present");
        assertEquals(0, tree.rank(0), "absent value before all");
        assertEquals(1, tree.rank(2), "absent value between");
        assertEquals(5, tree.rank(100), "absent value after all");
    }

    @Property
    boolean matchesTreeSetUnderChurn(@ForAll("ops") final List<int[]> ops) {
        final OrderStatisticTree<Integer> tree = new OrderStatisticTree<>(Comparator.naturalOrder());
        final TreeSet<Integer> oracle = new TreeSet<>();
        for (final int[] op : ops) {
            if (op[0] == 0) {
                tree.insert(op[1]);
                oracle.add(op[1]);
            } else {
                tree.delete(op[1]);
                oracle.remove(op[1]);
            }
            assertEquals(new ArrayList<>(oracle), tree.toList(), "in-order must match a sorted set");
            assertEquals(oracle.size(), tree.size());
        }
        final List<Integer> sorted = new ArrayList<>(oracle);
        for (int i = 0; i < sorted.size(); i++) {
            assertEquals(sorted.get(i), tree.select(i), "select(i) must equal the i-th sorted element");
        }
        return true;
    }

    @Provide
    Arbitrary<List<int[]>> ops() {
        final Arbitrary<int[]> op = Combinators.combine(
                Arbitraries.integers().between(0, 1),
                Arbitraries.integers().between(0, 25)).as((kind, value) -> new int[] {kind, value});
        return op.list().ofMaxSize(80);
    }
}
