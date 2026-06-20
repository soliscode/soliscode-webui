package com.soliscode.webui.view;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * One client subscription's view over a {@link MaterializedTable}: a flat {@link ViewInstance} or a
 * {@link TreeViewInstance}. Package-private — the table fans record changes out to its views through
 * this, and exposes the control surface (sort/viewport/expansion) the subscription layer drives.
 */
interface SubscriptionView extends AutoCloseable {

    /** Seed initial membership from the table's current rows and emit the first window. */
    void seed(Map<RecordKey, FieldMap> rows);

    /** Apply one record change (insert/update/delete via null {@code current}) and emit any deltas. */
    void onRowChange(RecordKey key, FieldMap previous, FieldMap current);

    /** The table was cleared; drop membership and re-emit. */
    void onClear();

    /** Membership size — the view's total visible row count (collapsed subtrees excluded for trees). */
    long membershipSize();

    /** Replace the sort and re-emit. */
    void updateSort(List<SortKey> sort);

    /** Scroll the viewport and emit the window difference. */
    void setViewport(Viewport viewport);

    /** Replace the expanded-key set (tree views); a flat view ignores it. */
    default void updateExpanded(Set<RecordKey> expanded) {
        // flat views have no hierarchy
    }

    @Override
    void close();
}
