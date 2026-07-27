package com.soliscode.webui.view;

/**
 * The answer to a locate query (#53): the {@code index} + {@code key} of a row in the view's current
 * sorted order, or {@code found = false} when the query is unanswerable (non-string / non-primary-sort
 * column, tree view, all-null column) or has no match. Index/key are meaningless unless {@code found}.
 */
public record LocateResult(boolean found, int index, String key) {

    private static final LocateResult NOT_FOUND = new LocateResult(false, 0, "");

    public static LocateResult notFound() {
        return NOT_FOUND;
    }

    public static LocateResult at(final int index, final String key) {
        return new LocateResult(true, index, key);
    }
}
