package com.soliscode.webui.view;

/**
 * The window of ranks a client is currently viewing: rows {@code [offset, offset+limit)} of the
 * sorted membership (view-engine.md §Viewport). Overscan is a later optimization; M1.5 windows the
 * exact visible range.
 */
public record Viewport(int offset, int limit) {

    public Viewport {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be non-negative");
        }
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be non-negative");
        }
    }

    public static Viewport of(final int offset, final int limit) {
        return new Viewport(offset, limit);
    }
}
