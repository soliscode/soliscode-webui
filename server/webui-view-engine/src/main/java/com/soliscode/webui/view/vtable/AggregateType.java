package com.soliscode.webui.view.vtable;

/**
 * The carrier type of an aggregate's output column, declared up front (from the virtual table's metadata
 * schema) rather than learned from the first data value — so the output is deterministically typed even
 * across heterogeneous or null inputs. {@link #LONG} sums convert exactly (overflow fails loudly rather
 * than silently wrapping).
 */
public enum AggregateType {
    LONG,
    DOUBLE,
    DECIMAL
}
