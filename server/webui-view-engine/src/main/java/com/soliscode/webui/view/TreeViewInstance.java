/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A hierarchical (tree) view over a {@link MaterializedTable} (view-engine.md §Tree views): rows are
 * flattened pre-order over a self-referencing {@code parentKey} relation — roots first (sorted by the
 * view's sort), then each EXPANDED node's children (sorted), recursively; collapsed subtrees are
 * excluded from membership (their descendants don't count toward {@code totalRows}). Each emitted row
 * carries the synthetic {@link #DEPTH_FIELD} + {@link #HAS_CHILDREN_FIELD} so the client renders the
 * indent + caret without holding any tree structure (tables.md T18). The expand set lives here and is
 * replaced by {@link #updateExpanded}.
 *
 * <p>MVP: a full O(visible) re-flatten on each change (correctness first). The doc's incremental
 * depth-bounded subtree update + a shared children index are the performance follow-up. All operations
 * run under the owning table's monitor (the table serializes the per-record path), matching
 * {@link ViewInstance}.
 */
public final class TreeViewInstance extends SubscriptionView {

    /** Reserved synthetic field: a row's zero-based tree depth. */
    public static final String DEPTH_FIELD = "_sc_depth";
    /** Reserved synthetic field: whether a row has children (an expandable node). */
    public static final String HAS_CHILDREN_FIELD = "_sc_hasChildren";

    private final MaterializedTable table;
    private final WindowDiffer differ;
    private final String parentKeyColumn;
    private final Map<RecordKey, FieldMap> members = new HashMap<>();

    private List<SortKey> sort;
    private Set<RecordKey> expanded;
    private Viewport viewport;

    TreeViewInstance(final MaterializedTable owner, final String parentColumn, final List<SortKey> sortKeys,
            final Set<RecordKey> expandedKeys, final Viewport window, final ViewDeltaSink deltaSink) {
        this.table = owner;
        this.parentKeyColumn = Objects.requireNonNull(parentColumn, "parentColumn");
        this.sort = List.copyOf(sortKeys);
        this.expanded = Set.copyOf(expandedKeys);
        this.viewport = Objects.requireNonNull(window, "window");
        this.differ = new WindowDiffer(Objects.requireNonNull(deltaSink, "deltaSink"));
    }

    @Override
    public long membershipSize() {
        synchronized (table) {
            return flatten().size();
        }
    }

    @Override
    public void updateSort(final List<SortKey> newSort) {
        synchronized (table) {
            this.sort = List.copyOf(newSort);
            emit();
        }
    }

    @Override
    public void updateExpanded(final Set<RecordKey> newExpanded) {
        synchronized (table) {
            this.expanded = Set.copyOf(newExpanded);
            emit();
        }
    }

    /**
     * Sets both sort and expansion under one critical section so a full-state update emits once. A tree
     * view does not filter (tables.md T8 is flat-only for the MVP; a tree+filter SUBSCRIBE is rejected),
     * so the filter argument is ignored.
     */
    @Override
    public void applyUpdate(final List<SortKey> newSort, final RowFilter ignoredFilter,
            final Set<RecordKey> newExpanded) {
        synchronized (table) {
            this.sort = List.copyOf(newSort);
            this.expanded = Set.copyOf(newExpanded);
            emit();
        }
    }

    @Override
    public void setViewport(final Viewport newViewport) {
        synchronized (table) {
            this.viewport = Objects.requireNonNull(newViewport, "newViewport");
            emit();
        }
    }

    @Override
    public void close() {
        synchronized (table) {
            table.removeView(this);
        }
    }

    @Override
    void seed(final Map<RecordKey, FieldMap> rows) {
        members.putAll(rows);
        emit();
    }

    @Override
    void onRowChange(final RecordKey key, final @Nullable FieldMap previous,
            final @Nullable FieldMap current) {
        if (current == null) {
            members.remove(key);
        } else {
            members.put(key, current);
        }
        // MVP: any structural input can change order/membership across the tree, so re-flatten fully.
        emit();
    }

    @Override
    void onClear() {
        members.clear();
        emit();
    }

    @Override
    void beginBatch() {
        differ.beginBatch();
    }

    @Override
    void endBatch() {
        differ.endBatch();
    }

    /** The total and the window as ONE batch, so no flush can show one without the other (#306). */
    private void emit() {
        final List<Row> visible = flatten();
        differ.beginBatch();
        try {
            differ.emitTotalIfChanged(visible.size());
            final int size = visible.size();
            final int from = Math.min(viewport.offset(), size);
            final int to = (int) Math.min((long) viewport.offset() + viewport.limit(), size);
            differ.emitWindow(from, visible.subList(from, to));
        } finally {
            differ.endBatch();
        }
    }

    /** The visible rows in pre-order DFS, each enriched with depth + hasChildren. */
    private List<Row> flatten() {
        final Set<String> keyValues = new HashSet<>(members.size() * 2);
        for (final RecordKey key : members.keySet()) {
            keyValues.add(key.value());
        }
        final Map<String, List<RecordKey>> childrenByParent = new HashMap<>();
        final List<RecordKey> roots = new ArrayList<>();
        for (final Map.Entry<RecordKey, FieldMap> entry : members.entrySet()) {
            final String parent = parentValue(entry.getValue());
            if (parent != null && keyValues.contains(parent)) {
                childrenByParent.computeIfAbsent(parent, _ -> new ArrayList<>()).add(entry.getKey());
            } else {
                roots.add(entry.getKey()); // no parent, or a dangling parent ref → a root
            }
        }
        final RowComparator comparator = new RowComparator(sort);
        sortByRow(roots, comparator);

        // Full-forest reachability IGNORING expansion: this distinguishes collapsed children (reachable
        // from a root — intentionally hidden, NOT surfaced) from rootless-cycle members (unreachable —
        // surfaced as roots so data is never silently dropped).
        final Set<RecordKey> reachable = new HashSet<>(members.size() * 2);
        final Deque<RecordKey> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            final RecordKey key = queue.poll();
            if (!reachable.add(key)) {
                continue;
            }
            queue.addAll(childrenByParent.getOrDefault(key.value(), List.of()));
        }
        final List<RecordKey> seeds = new ArrayList<>(roots);
        if (reachable.size() < members.size()) {
            final List<RecordKey> orphans = new ArrayList<>();
            for (final RecordKey key : members.keySet()) {
                if (!reachable.contains(key)) {
                    orphans.add(key);
                }
            }
            sortByRow(orphans, comparator);
            seeds.addAll(orphans); // rootless-cycle members become additional depth-0 roots
        }

        final List<Row> out = new ArrayList<>(members.size());
        drain(seeds, childrenByParent, comparator, out, new HashSet<>(members.size() * 2));
        return out;
    }

    /**
     * Iterative pre-order DFS from {@code seeds} (already sorted), pushing each expanded node's children
     * in reverse so the first sorted child pops next. Iterative (not recursive) so a deeply-nested
     * expanded tree can't overflow the call stack.
     */
    private void drain(final List<RecordKey> seeds, final Map<String, List<RecordKey>> childrenByParent,
            final RowComparator comparator, final List<Row> out, final Set<RecordKey> visited) {
        final Deque<Frame> stack = new ArrayDeque<>();
        pushReversed(stack, seeds, 0);
        while (!stack.isEmpty()) {
            final Frame frame = stack.pop();
            if (!visited.add(frame.key())) {
                continue; // cycle/duplicate guard
            }
            final FieldMap fields = members.get(frame.key());
            if (fields == null) {
                continue;
            }
            final List<RecordKey> children = childrenByParent.getOrDefault(frame.key().value(), List.of());
            final boolean hasChildren = !children.isEmpty();
            out.add(new Row(frame.key(), enrich(fields, frame.depth(), hasChildren)));
            if (hasChildren && expanded.contains(frame.key())) {
                final List<RecordKey> sorted = new ArrayList<>(children);
                sortByRow(sorted, comparator);
                pushReversed(stack, sorted, frame.depth() + 1);
            }
        }
    }

    private static void pushReversed(final Deque<Frame> stack, final List<RecordKey> sortedKeys, final int depth) {
        for (int i = sortedKeys.size() - 1; i >= 0; i--) {
            stack.push(new Frame(sortedKeys.get(i), depth));
        }
    }

    private record Frame(RecordKey key, int depth) {
    }

    private void sortByRow(final List<RecordKey> keys, final RowComparator comparator) {
        keys.sort((a, b) -> comparator.compare(memberRow(a), memberRow(b)));
    }

    private Row memberRow(final RecordKey key) {
        return new Row(key, Objects.requireNonNull(members.get(key), "every sorted key is a member"));
    }

    private @Nullable String parentValue(final FieldMap fields) {
        final Object value = fields.get(parentKeyColumn);
        if (value == null) {
            return null;
        }
        final String text = String.valueOf(value);
        return text.isEmpty() ? null : text;
    }

    private static FieldMap enrich(final FieldMap fields, final int depth, final boolean hasChildren) {
        return fields.merge(FieldMap.builder()
                .put(DEPTH_FIELD, Long.valueOf(depth))
                .put(HAS_CHILDREN_FIELD, Boolean.valueOf(hasChildren))
                .build());
    }
}
