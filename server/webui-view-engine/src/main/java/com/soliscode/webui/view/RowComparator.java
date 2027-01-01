/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.Comparator;
import java.util.List;

/**
 * Orders {@link Row}s by a {@link SortKey} list, typed per column ({@link FieldValues}), breaking
 * ties by record key ascending. The key tiebreak is always ascending regardless of a key's
 * direction, giving a stable, total, deterministic order — the single source of truth shared by the
 * view tree and the batch-recompute oracle.
 */
final class RowComparator implements Comparator<Row> {

    private final List<SortKey> keys;

    RowComparator(final List<SortKey> sortKeys) {
        this.keys = List.copyOf(sortKeys);
    }

    @Override
    public int compare(final Row a, final Row b) {
        for (final SortKey key : keys) {
            int c = FieldValues.compare(a.fields().get(key.column()), b.fields().get(key.column()));
            if (key.direction() == SortKey.Direction.DESC) {
                c = Integer.compare(0, c);   // not -c, which leaves Integer.MIN_VALUE negative
            }
            if (c != 0) {
                return c;
            }
        }
        return a.key().value().compareTo(b.key().value());
    }
}
