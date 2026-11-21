/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.protocol.generated.v1.RefreshOutcome;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.TableHealth;
import com.soliscode.webui.view.FilterCompileException;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.RowFilters;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.Viewport;

/**
 * Wire shapes to view shapes: a SUBSCRIBE's sort, viewport, filter and expand set, and a refresh's
 * outcome (doc 08).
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

    /**
     * Compile a wire filter AND the subscription's scope — the ONLY way a subscription's filter is
     * built, so the scope cannot be left off one path.
     *
     * <p>It was left off one path. The scope predicate was applied at SUBSCRIBE and not at
     * SUBSCRIBE_UPDATE, which is FULL-STATE: the first update a table view sent — a sort, a search, a
     * link overlay — replaced the live filter with one that had no scope in it, and the panel then
     * showed every scope resident in the shared MaterializedTable. It did not look like a missing
     * predicate; it looked like duplicate rows, because a tid repeats across processes.
     *
     * <p>So the two steps are one method rather than two calls a site can make in isolation. The
     * lesson is the one this issue keeps teaching: a rule enforced at each caller is a rule that will
     * be missed at the caller nobody was thinking about.
     *
     * <p>The scope's equality predicate is keyed by param ID on the way in and by COLUMN on the way out:
     * a value travels under the name the source knows, and a row carries it in the column the table
     * declares. Conflating the two silently produces a predicate over a column that does not exist,
     * which matches nothing — an empty panel that looks exactly like an empty directory.
     */
    static RowFilter scopedFilter(final String wireFilter,
            final Map<String, FieldType> fieldTypes, final FieldMap scope,
            final MarketDataBackend.@Nullable TableHandle handle) throws FilterCompileException {
        return ScopePredicate.and(compileFilter(wireFilter, fieldTypes), scope, handle, fieldTypes);
    }

    /**
     * Compiles the wire filter string into a membership {@link RowFilter} (blank ⇒ admit all). The
     * Phase-3 entitlement predicate (doc 09) composes here as {@code entitlement && userFilter}; the MVP
     * entitlement is a pass-through, so the user filter is the membership filter.
     */
    private static RowFilter compileFilter(final String json, final Map<String, FieldType> fieldTypes) {
        return RowFilters.compile(FilterCodec.parse(json), fieldTypes);
    }

    /** Maps the SWP {@code hierarchy_expand} key strings to the view engine's record keys. */
    static Set<RecordKey> expanded(final List<String> keys) {
        final Set<RecordKey> expanded = new HashSet<>(keys.size() * 2);
        for (final String key : keys) {
            expanded.add(RecordKey.of(key));
        }
        return expanded;
    }

    /** A plugin host's refresh outcome as the wire's. */
    static RefreshOutcome wireOutcome(
            final com.soliscode.webui.plugin.host.RefreshOutcome outcome) {
        return switch (outcome) {
            case APPLIED -> RefreshOutcome.REFRESH_OUTCOME_APPLIED;
            case SOURCE_FAILED -> RefreshOutcome.REFRESH_OUTCOME_SOURCE_FAILED;
            case CANCELLED -> RefreshOutcome.REFRESH_OUTCOME_CANCELLED;
        };
    }

    /** A HIERARCHY descriptor's parent column, or null for a flat view. */
    static @Nullable String parentKeyOf(final Subscribe sub) {
        return sub.hasHierarchy() ? sub.getHierarchy().getParentKey() : null;
    }

    /**
     * The wire form of a source's health.
     *
     * <p><strong>The detail does not travel.</strong> A source's health detail is operator-facing and
     * is written by plugin code: it routinely carries a JDBC URL, an exception message, a host or a
     * path, and this frame goes to every entitled client. The state is what a panel renders; the
     * reason belongs in the server log, where it already is.
     */
    static com.soliscode.webui.protocol.generated.v1.TableStatus statusFrame(
            final com.soliscode.webui.transport.spi.TableStatus status) {
        final TableHealth health = switch (status.state()) {
            case LIVE -> TableHealth.TABLE_HEALTH_LIVE;
            case STALE -> TableHealth.TABLE_HEALTH_STALE;
            case ERROR -> TableHealth.TABLE_HEALTH_ERROR;
        };
        return com.soliscode.webui.protocol.generated.v1.TableStatus.newBuilder().setHealth(health).build();
    }
}
