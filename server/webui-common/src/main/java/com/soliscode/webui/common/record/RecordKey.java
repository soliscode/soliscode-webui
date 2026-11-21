/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.record;

import java.util.Objects;

/**
 * Stable per-table record identity (assumption A8, doc 06 §Record model). All deltas for one key
 * are ordered; the key is the unit of conflation and partitioning.
 *
 * @param value the key's text, unique within its table; also what {@link #toString()} returns
 */
public record RecordKey(String value) {

    /**
     * Validates the key.
     *
     * @throws NullPointerException if {@code value} is null
     */
    public RecordKey {
        Objects.requireNonNull(value, "value");
    }

    /**
     * The key with the given text.
     *
     * @param value the key's text
     * @return the key
     * @throws NullPointerException if {@code value} is null
     */
    public static RecordKey of(final String value) {
        return new RecordKey(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
