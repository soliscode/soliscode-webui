package com.soliscode.webui.common.record;

import java.util.Objects;

/**
 * Stable per-table record identity (assumption A8, doc 06 §Record model). All deltas for one key
 * are ordered; the key is the unit of conflation and partitioning.
 */
public record RecordKey(String value) {

    public RecordKey {
        Objects.requireNonNull(value, "value");
    }

    public static RecordKey of(final String value) {
        return new RecordKey(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
