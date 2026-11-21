/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * The difference between what a pull source just returned and what the framework already holds
 * (ADR-0035 §4).
 *
 * <p>This is the whole argument for putting pull sources here rather than in each plugin: a source
 * that polls internally re-implements this, and gets it subtly different. The framework already holds
 * the previous rows, so it is the only party that can diff without being told how.
 *
 * <p><strong>Pure, and separate from the thing that schedules it.</strong> The four rules below are
 * where a naive version goes wrong, and each of them is a property of the DIFF rather than of the
 * timer, the plugin or the bus — so they are testable without any of those.
 */
public final class SnapshotDiff {

    private SnapshotDiff() {
    }

    /**
     * What a refresh should emit.
     *
     * @param upserts rows that are new, or whose fields changed — emitted whole, never patched
     * @param deletes rows the framework holds that the snapshot did not return
     */
    public record Delta(Map<RecordKey, FieldMap> upserts, Set<RecordKey> deletes) {

        /** Copies both collections, so a delta is unmodifiable. */
        public Delta {
            upserts = Map.copyOf(upserts);
            deletes = Set.copyOf(deletes);
        }

        /**
         * Whether the refresh changed nothing.
         *
         * @return true when there is nothing to upsert or delete
         */
        public boolean isEmpty() {
            return upserts.isEmpty() && deletes.isEmpty();
        }
    }

    /**
     * Diff a freshly materialised scope against the rows already held for it.
     *
     * <p>Three of §4's four rules live here; the fourth (ordering is required only when truncating) is
     * a contract on the SOURCE, not something the diff can enforce — an unordered truncated snapshot
     * simply churns, which is why the ADR states it as an obligation rather than a check.
     *
     * @param held      the rows the framework currently holds FOR THIS SCOPE — never the whole table,
     *                  or a refresh of one directory would delete every other directory's rows
     * @param fresh     what the source just returned for this scope
     * @param truncated whether the source cut the result at {@code maxRows}
     * @return the rows to upsert whole and, unless {@code truncated}, the keys to delete
     */
    public static Delta between(final Map<RecordKey, FieldMap> held,
            final Map<RecordKey, FieldMap> fresh, final boolean truncated) {
        final Map<RecordKey, FieldMap> upserts = new LinkedHashMap<>();
        for (final Map.Entry<RecordKey, FieldMap> row : fresh.entrySet()) {
            final FieldMap previous = held.get(row.getKey());
            // Whole rows, never patches. A pull source returns a COMPLETE row, so a field that
            // disappeared between snapshots must disappear from the held row too — and a patch cannot
            // express a removal. Emitting the row entire is both simpler and the only correct answer.
            if (previous == null || !previous.equals(row.getValue())) {
                upserts.put(row.getKey(), row.getValue());
            }
        }
        // A TRUNCATED snapshot never generates deletes. It was cut at `maxRows` and says nothing
        // whatever about the rows beyond the cut, so reading their absence as deletion would delete
        // most of a large scope on every refresh — and then re-insert it on the next one, forever.
        final Set<RecordKey> deletes = new LinkedHashSet<>();
        if (!truncated) {
            for (final RecordKey key : held.keySet()) {
                if (!fresh.containsKey(key)) {
                    deletes.add(key);
                }
            }
        }
        return new Delta(upserts, deletes);
    }
}
