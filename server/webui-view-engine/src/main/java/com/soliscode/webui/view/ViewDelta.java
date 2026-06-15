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
     */
    record Enter(int rank, RecordKey key, FieldMap fields) implements ViewDelta {
        public Enter {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(fields, "fields");
        }
    }

    /** A row left the window; {@code rank} is its last known position. */
    record Leave(int rank, RecordKey key) implements ViewDelta {
        public Leave {
            Objects.requireNonNull(key, "key");
        }
    }

    /** A row already in the window moved from {@code fromRank} to {@code toRank}. */
    record Move(int fromRank, int toRank, RecordKey key) implements ViewDelta {
        public Move {
            Objects.requireNonNull(key, "key");
        }
    }

    /** A row already in the window changed; {@code changed} carries only the differing fields. */
    record Patch(int rank, RecordKey key, FieldMap changed) implements ViewDelta {
        public Patch {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(changed, "changed");
        }
    }

    /** The total membership size changed (drives the client scrollbar/total). */
    record TotalRows(long total) implements ViewDelta {
    }
}
