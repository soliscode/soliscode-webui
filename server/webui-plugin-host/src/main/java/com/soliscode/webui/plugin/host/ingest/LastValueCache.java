/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.ScopeMembership;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;

/**
 * A keyed last-value view of a table, built by applying the delta stream (plugin-host.md §Snapshot
 * service). When a plugin has no {@code snapshot()} of its own, the host serves snapshots from this
 * cache: {@link #rows(String)} returns the current row per key, which the transport stamps with the
 * per-partition high-water seq.
 *
 * <p>The cache is updated <em>before</em> the matching record is published (see
 * {@link SourceIngestBridge}), so it never lags the transport's seq counters — upholding the
 * {@code SnapshotProvider} contract that a snapshot reflects every record emitted so far, and keyed
 * last-value semantics make rows newer than the watermark harmless on resume.
 */
public final class LastValueCache {

    private final Map<RecordKey, FieldMap> rows = new ConcurrentHashMap<>();

    /** An empty cache. */
    public LastValueCache() {
        // nothing to initialise beyond the empty map
    }

    /**
     * Apply a delta: {@code Upsert} replaces, {@code Patch} merges, {@code Delete}/{@code Clear} remove.
     *
     * @param delta the change, as the ingest bridge is about to publish it; a {@code Patch} on an absent key
     *              inserts its changed fields
     */
    public void apply(final RecordDelta delta) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> rows.put(upsert.key(), upsert.fields());
            case RecordDelta.Patch patch -> rows.merge(patch.key(), patch.changed(), FieldMap::merge);
            case RecordDelta.Delete delete -> rows.remove(delete.key());
            case RecordDelta.Clear ignored -> rows.clear();
        }
    }

    /**
     * The current keyed last-value rows for {@code tableId} (seq/srcTs are stamped by the transport).
     *
     * @param tableId the table id stamped on each record; the cache holds one table, so it does not filter
     * @return every held row, with seq and srcTs 0
     */
    public List<TableRecord> rows(final String tableId) {
        return rows(tableId, FieldMap.empty());
    }

    /**
     * The rows belonging to one <em>scope</em> of the table (ADR-0035 §3).
     *
     * <p>Every scope of a table shares this one cache, so a snapshot for `/home` must not hand back
     * `/etc`'s rows just because they are still resident. Empty params mean the whole table, which is
     * every table that declares none.
     *
     * @param tableId the table id stamped on each record; the cache holds one table, so it does not filter
     * @param params  the scope, keyed by param column; empty for the whole table
     * @return the held rows whose param columns match {@code params}, with seq and srcTs 0
     */
    public List<TableRecord> rows(final String tableId, final FieldMap params) {
        final List<TableRecord> out = new ArrayList<>(rows.size());
        for (final Map.Entry<RecordKey, FieldMap> entry : rows.entrySet()) {
            if (inScope(entry.getValue(), params)) {
                out.add(new TableRecord(tableId, entry.getKey(), 0L, 0L, entry.getValue()));
            }
        }
        return out;
    }

    /**
     * Drop the rows of one released scope that no <em>retained</em> scope still holds, returning how
     * many went.
     *
     * <p>Called when the last demand for a scope is released. This is a local eviction, not a
     * deletion: nothing is published, because the source never said those rows ceased to exist. Empty
     * params would match every row, which would make "release one scope" mean "clear the table", so
     * they are refused rather than obeyed.
     *
     * <p><strong>Why `retained` rather than trusting disjointness.</strong> §3's key rules make two
     * scopes of a table disjoint <em>when both name the same params</em>, and it is tempting to stop
     * there. But a scope is a {@link FieldMap}, and one scope's params can be a SUBSET of another's —
     * {@code {dir:/home}} and {@code {dir:/home, depth:2}} — in which case releasing the broader one
     * matches, and would evict, the narrower one's rows while it is still open. Checking what is still
     * held costs a pass over the remaining scopes and removes the need for that argument entirely: a
     * row goes only when nothing wants it.
     *
     * <p>A row that does not carry the param column at all matches no scope, so it is never evicted
     * here. That is deliberate: such a row is a plugin bug (§3 requires the param to be a column), and
     * silently deleting data nobody can attribute is the worse of the two failures.
     *
     * @param params   the released scope, keyed by param column; must not be empty
     * @param retained the scopes of this table still held, whose rows are kept
     * @return how many rows were evicted
     * @throws IllegalArgumentException when {@code params} is empty
     */
    public int evictScope(final FieldMap params, final Collection<FieldMap> retained) {
        if (params.size() == 0) {
            throw new IllegalArgumentException("refusing to evict every row for an empty scope");
        }
        final int before = rows.size();
        // SHARED with the UI server's store (#242): `ScopeMembership` is the one home for the
        // comparison, the absent-column rule and the any-scope question, because `MaterializedTable`
        // needs all three and `webui-view-engine` cannot depend on this module. Keeping a private copy
        // here would be the two-gate drift this helper exists to prevent.
        // Through the private wrapper like the other three sites, not straight to `ScopeMembership`:
        // the wrapper is where the #186 comparison reasoning lives, and one of four call sites
        // bypassing it is how that reasoning stops being found.
        rows.entrySet().removeIf(entry -> inScope(entry.getValue(), params)
                && !ScopeMembership.inAnyScope(entry.getValue(), retained));
        return before - rows.size();
    }

    /**
     * Whether a row belongs to a scope — decided by the param COLUMNS IN THE ROW, never by its
     * {@link RecordKey}.
     *
     * <p>The key is an opaque plugin-chosen string; nothing can be parsed out of it. That is precisely
     * why ADR-0035 §3 requires every param to be a column of its table: the column values are what
     * make a row's scope derivable here, and a table that published without them would produce rows
     * nobody could attribute.
     */
    private static boolean inScope(final FieldMap row, final FieldMap params) {
        // Delegates to the shared rule (#242) rather than repeating it. The reasoning it carries is
        // still worth having here, because this is where it was paid for: ScopeValues, not equals
        // (#186), and wrong in BOTH directions — `scopedRows` returning empty makes every pull refresh
        // diff against nothing, so the whole scope is re-upserted each cadence tick, and `evictScope`
        // matching nothing means a released scope's rows are never evicted.
        return ScopeMembership.inScope(row, params);
    }

    /**
     * The rows held for one scope, keyed — what a pull refresh diffs against (ADR-0035 §4).
     *
     * <p>Keyed rather than {@link #rows(String, FieldMap)}'s list, because a diff looks rows up by
     * key and would otherwise rebuild the same map on every refresh. Scoped rather than whole-table
     * for the reason that matters: diffing a refresh of ONE directory against every directory's rows
     * would delete all the others.
     *
     * @param params the scope, keyed by param column; empty for the whole table
     * @return a new map of the matching rows, in the cache's iteration order
     */
    public Map<RecordKey, FieldMap> scopedRows(final FieldMap params) {
        final Map<RecordKey, FieldMap> out = new java.util.LinkedHashMap<>();
        for (final Map.Entry<RecordKey, FieldMap> entry : rows.entrySet()) {
            if (inScope(entry.getValue(), params)) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    /**
     * Whether a key is currently held — used to tell an insert-shaped patch from a real one.
     *
     * @param key the row key
     * @return true when a row is held for it, in any scope
     */
    public boolean contains(final RecordKey key) {
        return rows.containsKey(key);
    }

    /**
     * Whether the row held for {@code key} is a MEMBER of {@code params} (#239).
     *
     * <p>What a scoped stream asks before patching a row it did not insert. Every scope of a table
     * shares this cache, so a key held here may have been put there by a different stream — and a
     * patch carrying only what changed cannot be attributed from its own fields, which is the whole
     * reason it needs asking.
     *
     * <p><strong>Membership, not exclusive ownership.</strong> Two scopes can both hold one row:
     * a scope is a {@link FieldMap} and {@code {dir}} is a subset of {@code {dir, depth}}, which is
     * why {@link #evictScope} asks what is still retained rather than arguing about shapes. So this
     * answers "does this row belong to the asking scope", and two overlapping streams may both
     * legitimately patch it. A rule written around disjointness would refuse the narrower one.
     *
     * <p>Answers {@code false} for a key that is not held at all, so a caller cannot mistake
     * "absent" for "mine" — the fail-closed direction, and the insert-shaped case is
     * {@link #contains}'s to distinguish.
     *
     * @param key    the row key a patch names
     * @param params the asking stream's scope, keyed by param column
     * @return true when a row is held for {@code key} and its param columns match {@code params}
     */
    public boolean heldInScope(final RecordKey key, final FieldMap params) {
        final FieldMap held = rows.get(key);
        return held != null && inScope(held, params);
    }

    /**
     * How many rows are held, across every scope.
     *
     * @return the number of keys
     */
    public int size() {
        return rows.size();
    }
}
