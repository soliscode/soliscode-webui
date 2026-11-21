/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.List;

/**
 * The answer to a RANGE query (#53 slice 2): the row {@code keys} of a contiguous selection range between
 * two anchors in the view's current sorted order. {@code resolved = false} when an anchor key is no longer
 * in the view (deleted / filtered out) — the client single-selects the target. {@code truncated = true} when
 * the span exceeds the server's bound (a key count or a byte budget): {@code keys} is EMPTY (a too-large
 * range is never silently partial-selected) and {@code spanCount} carries the full size for a notice.
 *
 * @param resolved {@code false} when an anchor key is no longer in the view
 * @param truncated {@code true} when the span exceeds the server's bound and {@code keys} is empty
 * @param keys the range's row keys in sorted order; copied, so the list is immutable
 * @param spanCount the number of rows the range spans, also when truncated ({@code 0} when unresolved)
 */
public record RangeResult(boolean resolved, boolean truncated, List<String> keys, int spanCount) {

    private static final RangeResult UNRESOLVED = new RangeResult(false, false, List.of(), 0);

    /**
     * Copies {@code keys} into an immutable list.
     *
     * @param resolved {@code false} when an anchor key is no longer in the view
     * @param truncated {@code true} when the span exceeds the server's bound
     * @param keys the range's row keys; must not be {@code null} nor contain {@code null}
     * @param spanCount the number of rows the range spans
     */
    public RangeResult {
        keys = List.copyOf(keys);
    }

    /**
     * An anchor key is not in the view.
     *
     * @return the shared unresolved result: no keys, a span count of {@code 0}
     */
    public static RangeResult unresolved() {
        return UNRESOLVED;
    }

    /**
     * The span ({@code spanCount} rows) exceeds the bound — no keys, the client keeps a single-select.
     *
     * @param spanCount the full number of rows the range would span
     * @return a resolved, truncated result with no keys
     */
    public static RangeResult truncated(final int spanCount) {
        return new RangeResult(true, true, List.of(), spanCount);
    }

    /**
     * The resolved range keys (in sorted order), where {@code keys.size() == spanCount}.
     *
     * @param keys the range's row keys in sorted order; copied
     * @param spanCount the number of rows in the range
     * @return a resolved, untruncated result
     */
    public static RangeResult of(final List<String> keys, final int spanCount) {
        return new RangeResult(true, false, keys, spanCount);
    }
}
