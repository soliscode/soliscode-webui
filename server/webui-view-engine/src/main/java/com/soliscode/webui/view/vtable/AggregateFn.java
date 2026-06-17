package com.soliscode.webui.view.vtable;

/**
 * Incremental aggregate functions (doc 06 §Virtual table model). This slice covers the additive
 * functions — those maintainable from a running total + member count without indexing the values:
 * {@link #SUM}, {@link #COUNT}, {@link #AVG}. The indexed functions (min/max with index, last) land in
 * a following slice.
 */
public enum AggregateFn {
    SUM,
    COUNT,
    AVG
}
