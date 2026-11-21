/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

/**
 * The answer to a locate query (#53): the {@code index} + {@code key} of a row in the view's current
 * sorted order, or {@code found = false} when the query is unanswerable (non-string / non-primary-sort
 * column, tree view, all-null column) or has no match. Index/key are meaningless unless {@code found}.
 *
 * @param found whether a matching row was located
 * @param index the matching row's 0-based position in the view's sorted order ({@code 0} from {@link #notFound()})
 * @param key the matching row's record key ({@code ""} from {@link #notFound()})
 */
public record LocateResult(boolean found, int index, String key) {

    private static final LocateResult NOT_FOUND = new LocateResult(false, 0, "");

    /**
     * The shared "no answer" result.
     *
     * @return a result with {@code found = false}, index {@code 0} and an empty key
     */
    public static LocateResult notFound() {
        return NOT_FOUND;
    }

    /**
     * A located row.
     *
     * @param index the row's 0-based position in the view's sorted order
     * @param key the row's record key
     * @return a result with {@code found = true}
     */
    public static LocateResult at(final int index, final String key) {
        return new LocateResult(true, index, key);
    }
}
