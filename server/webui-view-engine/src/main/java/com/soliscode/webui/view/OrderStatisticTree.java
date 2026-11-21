/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A size-augmented, self-balancing (AVL) binary search tree giving O(log n) insert/delete plus
 * rank-ordered {@link #select} and range extraction — the order index behind a {@link ViewInstance}
 * (view-engine.md §Order). Elements are unique under the comparator (the {@link RowComparator}'s key
 * tiebreak guarantees this), so an equal-comparing insert is a no-op.
 *
 * @param <T> element type
 */
final class OrderStatisticTree<T> {

    private final Comparator<? super T> comparator;
    private @Nullable Node<T> root;

    OrderStatisticTree(final Comparator<? super T> ordering) {
        this.comparator = ordering;
    }

    int size() {
        return size(root);
    }

    void insert(final T value) {
        root = insert(root, value);
    }

    void delete(final T value) {
        root = delete(root, value);
    }

    boolean contains(final T value) {
        Node<T> node = root;
        while (node != null) {
            final int c = comparator.compare(value, node.value);
            if (c == 0) {
                return true;
            }
            node = c < 0 ? node.left : node.right;
        }
        return false;
    }

    /** The 0-based {@code index}-th element in sort order. */
    T select(final int index) {
        if (index < 0 || index >= size(root)) {
            throw new IndexOutOfBoundsException("index " + index + " of size " + size(root));
        }
        // The bounds check above and the size augmentation keep every step inside the tree: a rank
        // below the left subtree's size has a left child, one above it has a right child.
        Node<T> node = Objects.requireNonNull(root, "a non-empty tree has a root");
        int remaining = index;
        while (true) {
            final int leftSize = size(node.left);
            if (remaining < leftSize) {
                node = Objects.requireNonNull(node.left, "a rank below the left size is in the left subtree");
            } else if (remaining == leftSize) {
                return node.value;
            } else {
                remaining -= leftSize + 1;
                node = Objects.requireNonNull(node.right, "a rank above the left size is in the right subtree");
            }
        }
    }

    /** The number of elements strictly less than {@code value} — its 0-based rank (O(log n)). */
    int rank(final T value) {
        int rank = 0;
        Node<T> node = root;
        while (node != null) {
            if (comparator.compare(value, node.value) <= 0) {
                node = node.left;
            } else {
                rank += size(node.left) + 1;
                node = node.right;
            }
        }
        return rank;
    }

    /** Elements at ranks {@code [from, toExclusive)} in sort order. */
    List<T> range(final int from, final int toExclusive) {
        final List<T> out = new ArrayList<>(Math.max(0, toExclusive - from));
        for (int i = from; i < toExclusive; i++) {
            out.add(select(i));
        }
        return out;
    }

    /** All elements in sort order (test/oracle helper). */
    List<T> toList() {
        final List<T> out = new ArrayList<>(size(root));
        inorder(root, out);
        return out;
    }

    private void inorder(final @Nullable Node<T> node, final List<T> out) {
        if (node == null) {
            return;
        }
        inorder(node.left, out);
        out.add(node.value);
        inorder(node.right, out);
    }

    private Node<T> insert(final @Nullable Node<T> node, final T value) {
        if (node == null) {
            return new Node<>(value);
        }
        final int c = comparator.compare(value, node.value);
        if (c < 0) {
            node.left = insert(node.left, value);
        } else if (c > 0) {
            node.right = insert(node.right, value);
        } else {
            return node;
        }
        update(node);
        return balance(node);
    }

    private @Nullable Node<T> delete(final @Nullable Node<T> node, final T value) {
        if (node == null) {
            return null;
        }
        final int c = comparator.compare(value, node.value);
        if (c < 0) {
            node.left = delete(node.left, value);
        } else if (c > 0) {
            node.right = delete(node.right, value);
        } else {
            if (node.left == null) {
                return node.right;
            }
            if (node.right == null) {
                return node.left;
            }
            Node<T> successor = node.right;
            while (successor.left != null) {
                successor = successor.left;
            }
            node.value = successor.value;
            node.right = delete(node.right, successor.value);
        }
        update(node);
        return balance(node);
    }

    private Node<T> balance(final Node<T> node) {
        final int factor = height(node.left) - height(node.right);
        if (factor > 1) {
            final Node<T> left = Objects.requireNonNull(node.left, "a left-heavy node has a left child");
            if (height(left.left) < height(left.right)) {
                node.left = rotateLeft(left);
            }
            return rotateRight(node);
        }
        if (factor < -1) {
            final Node<T> right = Objects.requireNonNull(node.right, "a right-heavy node has a right child");
            if (height(right.right) < height(right.left)) {
                node.right = rotateRight(right);
            }
            return rotateLeft(node);
        }
        return node;
    }

    private Node<T> rotateLeft(final Node<T> node) {
        // Called only on a right-heavy node, so it has a right child.
        final Node<T> pivot = Objects.requireNonNull(node.right, "rotateLeft needs a right child");
        node.right = pivot.left;
        pivot.left = node;
        update(node);
        update(pivot);
        return pivot;
    }

    private Node<T> rotateRight(final Node<T> node) {
        // Called only on a left-heavy node, so it has a left child.
        final Node<T> pivot = Objects.requireNonNull(node.left, "rotateRight needs a left child");
        node.left = pivot.right;
        pivot.right = node;
        update(node);
        update(pivot);
        return pivot;
    }

    private static void update(final Node<?> node) {
        node.height = 1 + Math.max(height(node.left), height(node.right));
        node.size = 1 + size(node.left) + size(node.right);
    }

    private static int size(final @Nullable Node<?> node) {
        return node == null ? 0 : node.size;
    }

    private static int height(final @Nullable Node<?> node) {
        return node == null ? 0 : node.height;
    }

    /** A balanced-tree node carrying subtree size and height augmentations. */
    private static final class Node<T> {

        private T value;
        private @Nullable Node<T> left;
        private @Nullable Node<T> right;
        private int height = 1;
        private int size = 1;

        private Node(final T initialValue) {
            this.value = initialValue;
        }
    }
}
