package com.soliscode.webui.view;

import java.util.List;

/**
 * The answer to a RANGE query (#53 slice 2): the row {@code keys} of a contiguous selection range between
 * two anchors in the view's current sorted order. {@code resolved = false} when an anchor key is no longer
 * in the view (deleted / filtered out) — the client single-selects the target. {@code truncated = true} when
 * the span exceeds the server's bound (a key count or a byte budget): {@code keys} is EMPTY (a too-large
 * range is never silently partial-selected) and {@code spanCount} carries the full size for a notice.
 */
public record RangeResult(boolean resolved, boolean truncated, List<String> keys, int spanCount) {

    private static final RangeResult UNRESOLVED = new RangeResult(false, false, List.of(), 0);

    public RangeResult {
        keys = List.copyOf(keys);
    }

    /** An anchor key is not in the view. */
    public static RangeResult unresolved() {
        return UNRESOLVED;
    }

    /** The span ({@code spanCount} rows) exceeds the bound — no keys, the client keeps a single-select. */
    public static RangeResult truncated(final int spanCount) {
        return new RangeResult(true, true, List.of(), spanCount);
    }

    /** The resolved range keys (in sorted order), where {@code keys.size() == spanCount}. */
    public static RangeResult of(final List<String> keys, final int spanCount) {
        return new RangeResult(true, false, keys, spanCount);
    }
}
