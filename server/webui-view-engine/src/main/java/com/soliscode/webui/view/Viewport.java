/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

/**
 * The window of ranks a client is currently viewing: rows {@code [offset, offset+limit)} of the
 * sorted membership (view-engine.md §Viewport). Overscan is a later optimization; M1.5 windows the
 * exact visible range.
 *
 * @param offset the rank of the first visible row (0-based)
 * @param limit the number of rows in the window
 */
public record Viewport(int offset, int limit) {

    /**
     * Validates the window.
     *
     * @param offset the rank of the first visible row; must be non-negative
     * @param limit the number of rows in the window; must be non-negative
     * @throws IllegalArgumentException if {@code offset} or {@code limit} is negative
     */
    public Viewport {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be non-negative");
        }
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be non-negative");
        }
    }

    /**
     * Creates a viewport.
     *
     * @param offset the rank of the first visible row; must be non-negative
     * @param limit the number of rows in the window; must be non-negative
     * @return the viewport {@code [offset, offset+limit)}
     * @throws IllegalArgumentException if {@code offset} or {@code limit} is negative
     */
    public static Viewport of(final int offset, final int limit) {
        return new Viewport(offset, limit);
    }
}
