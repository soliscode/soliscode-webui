package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
public final class TreeViewInstance implements SubscriptionView {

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
    public void seed(final Map<RecordKey, FieldMap> rows) {
        members.putAll(rows);
        emit();
    }

    @Override
    public void onRowChange(final RecordKey key, final FieldMap previous, final FieldMap current) {
        if (current == null) {
            members.remove(key);
        } else {
            members.put(key, current);
        }
        // MVP: any structural input can change order/membership across the tree, so re-flatten fully.
        emit();
    }

    @Override
    public void onClear() {
        members.clear();
        emit();
    }

    private void emit() {
        final List<Row> visible = flatten();
        differ.emitTotalIfChanged(visible.size());
        final int size = visible.size();
        final int from = Math.min(viewport.offset(), size);
        final int to = (int) Math.min((long) viewport.offset() + viewport.limit(), size);
        differ.emitWindow(from, visible.subList(from, to));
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
                childrenByParent.computeIfAbsent(parent, unused -> new ArrayList<>()).add(entry.getKey());
            } else {
                roots.add(entry.getKey()); // no parent, or a dangling parent ref → a root
            }
        }
        final RowComparator comparator = new RowComparator(sort);
        sortByRow(roots, comparator);
        final List<Row> out = new ArrayList<>(members.size());
        final Set<RecordKey> visited = new HashSet<>(members.size() * 2);
        for (final RecordKey root : roots) {
            visit(root, 0, childrenByParent, comparator, out, visited);
        }
        return out;
    }

    private void visit(final RecordKey key, final int depth, final Map<String, List<RecordKey>> childrenByParent,
            final RowComparator comparator, final List<Row> out, final Set<RecordKey> visited) {
        if (!visited.add(key)) {
            return; // cycle guard (a malformed parentKey chain must not loop)
        }
        final FieldMap fields = members.get(key);
        if (fields == null) {
            return;
        }
        final List<RecordKey> children = childrenByParent.getOrDefault(key.value(), List.of());
        final boolean hasChildren = !children.isEmpty();
        out.add(new Row(key, enrich(fields, depth, hasChildren)));
        if (hasChildren && expanded.contains(key)) {
            final List<RecordKey> sorted = new ArrayList<>(children);
            sortByRow(sorted, comparator);
            for (final RecordKey child : sorted) {
                visit(child, depth + 1, childrenByParent, comparator, out, visited);
            }
        }
    }

    private void sortByRow(final List<RecordKey> keys, final RowComparator comparator) {
        keys.sort((a, b) -> comparator.compare(new Row(a, members.get(a)), new Row(b, members.get(b))));
    }

    private String parentValue(final FieldMap fields) {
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
