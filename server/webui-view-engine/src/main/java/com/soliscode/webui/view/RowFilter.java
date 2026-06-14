package com.soliscode.webui.view;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * The client membership predicate for a view (view-engine.md §Membership). M1.5 takes a plain Java
 * predicate; the CEL-compiled, capped filter and the entitlement hook arrive in a later phase.
 */
@FunctionalInterface
public interface RowFilter {

    boolean test(RecordKey key, FieldMap row);

    /** A filter that admits every row. */
    static RowFilter all() {
        return (key, row) -> true;
    }
}
