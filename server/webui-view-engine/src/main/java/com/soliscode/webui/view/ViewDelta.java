/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A viewport-relevant change a {@link ViewInstance} emits to its {@link ViewDeltaSink}
 * (view-engine.md §Viewport). Only events whose old or new rank intersects the window produce
 * output: a row {@link Enter}s, {@link Leave}s, {@link Move}s between ranks within the window, is
 * {@link Patch}ed in place, and {@link TotalRows} reports the membership size whenever it changes.
 * Ranks are absolute indices into the sorted membership.
 */
public sealed interface ViewDelta
        permits ViewDelta.Enter, ViewDelta.Leave, ViewDelta.Move, ViewDelta.Patch, ViewDelta.TotalRows {

    /**
     * A row entered the window at {@code rank}, carrying its full fields. Also re-emitted as an
     * in-place full-row replace when an existing row's column set changes (which a field-diff
     * {@link Patch} cannot express); the client treats Enter as set-or-replace.
     *
     * @param rank the row's absolute index in the sorted membership
     * @param key the row's record key
     * @param fields the row's full field values
     */
    record Enter(int rank, RecordKey key, FieldMap fields) implements ViewDelta {
        /**
         * Rejects a {@code null} key or fields.
         *
         * @param rank the row's absolute index in the sorted membership
         * @param key the row's record key
         * @param fields the row's full field values
         * @throws NullPointerException if {@code key} or {@code fields} is {@code null}
         */
        public Enter {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(fields, "fields");
        }
    }

    /**
     * A row left the window; {@code rank} is its last known position.
     *
     * @param rank the row's last known absolute index in the sorted membership
     * @param key the row's record key
     */
    record Leave(int rank, RecordKey key) implements ViewDelta {
        /**
         * Rejects a {@code null} key.
         *
         * @param rank the row's last known absolute index
         * @param key the row's record key
         * @throws NullPointerException if {@code key} is {@code null}
         */
        public Leave {
            Objects.requireNonNull(key, "key");
        }
    }

    /**
     * A row already in the window moved from {@code fromRank} to {@code toRank}.
     *
     * @param fromRank the row's previous absolute index in the sorted membership
     * @param toRank the row's new absolute index
     * @param key the row's record key
     */
    record Move(int fromRank, int toRank, RecordKey key) implements ViewDelta {
        /**
         * Rejects a {@code null} key.
         *
         * @param fromRank the row's previous absolute index
         * @param toRank the row's new absolute index
         * @param key the row's record key
         * @throws NullPointerException if {@code key} is {@code null}
         */
        public Move {
            Objects.requireNonNull(key, "key");
        }
    }

    /**
     * A row already in the window changed; {@code changed} carries only the differing fields.
     *
     * @param rank the row's absolute index in the sorted membership
     * @param key the row's record key
     * @param changed only the fields whose values differ from the row as this view last emitted it
     */
    record Patch(int rank, RecordKey key, FieldMap changed) implements ViewDelta {
        /**
         * Rejects a {@code null} key or changed fields.
         *
         * @param rank the row's absolute index
         * @param key the row's record key
         * @param changed the differing fields
         * @throws NullPointerException if {@code key} or {@code changed} is {@code null}
         */
        public Patch {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(changed, "changed");
        }
    }

    /**
     * The total membership size changed (drives the client scrollbar/total).
     *
     * @param total the new number of rows in the view's membership
     */
    record TotalRows(long total) implements ViewDelta {
    }
}
