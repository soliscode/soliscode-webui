package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.Viewport;

/**
 * Wire shapes to view shapes: a SUBSCRIBE's sort and viewport (doc 08).
 *
 * <p>Pure, and pulled out of {@code ResumableSession} for its own sake — that file sits permanently
 * against the 2000-line Checkstyle cap, so every change to it has to buy its space from somewhere,
 * and a mapping with no session state in it is the honest place to buy from.
 */
final class SubscribeMapping {

    /** The default viewport height when a SUBSCRIBE declares none. */
    private static final int DEFAULT_LIMIT = 100;

    private SubscribeMapping() {
    }

    static List<SortKey> sort(final List<com.soliscode.webui.protocol.generated.v1.SortKey> sort) {
        final List<SortKey> result = new ArrayList<>(sort.size());
        for (final com.soliscode.webui.protocol.generated.v1.SortKey key : sort) {
            result.add(key.getDir() == com.soliscode.webui.protocol.generated.v1.SortDir.SORT_DIR_DESC
                    ? SortKey.desc(key.getColumn()) : SortKey.asc(key.getColumn()));
        }
        return result;
    }

    static Viewport viewport(final Subscribe sub, final int maxRows) {
        return sub.hasViewport()
                ? viewport(sub.getViewport(), maxRows)
                : Viewport.of(0, Math.min(DEFAULT_LIMIT, maxRows));
    }

    static Viewport viewport(final com.soliscode.webui.protocol.generated.v1.Viewport viewport,
            final int maxRows) {
        // first/last are proto uint32: read them unsigned in long space so a large but valid range
        // can't overflow / go negative before the clamp (doc 09 resource cap).
        final long first = Integer.toUnsignedLong(viewport.getFirst());
        final long last = Integer.toUnsignedLong(viewport.getLast());
        final long rows = last >= first ? Math.min(last - first + 1, maxRows) : 0;
        final int offset = (int) Math.min(first, Integer.MAX_VALUE);
        return Viewport.of(offset, (int) rows);
    }
}
