/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;
import java.util.Set;

/**
 * How many scope entries a virtual table reaches — COUNTED, never materialised (#236).
 *
 * <p>{@code VirtualScopeContract.reach} records one {@link VirtualScopeContract.Reached} per reached
 * PARAM — not per route, which is a grouping {@code Table.routes()} applies later over
 * {@link VirtualScopeContract.Reached#scopeKey()}. A chain of diamonds multiplies them all the same:
 * each level's entries are re-prefixed and copied once per route above it. Measured on
 * the only diamond shape ADR-0035 §5a permits — one branch carried by {@code ref}, the other pinned by
 * {@code literal}, because two {@code ref} routes into one column are refused — the top table's count
 * is exactly {@code 3·(2^levels − 1)}:
 *
 * <pre>
 *   levels:      2      4      6      8     10      12      14
 *   tables:      7     13     19     25     31      37      43
 *   entries:     9     45    189    765  3,069  12,285  49,149
 * </pre>
 *
 * <p>Doubling per level, and at 20 levels (61 tables) that extrapolates past 3M entries, each holding a
 * path String, retained for the life of the activation. #234 memoized the sub-WALK, which fixed a walk
 * that was pure waste; it cannot shrink an output that is itself exponential.
 *
 * <p><strong>The count is a recurrence, and that is the whole point.</strong> A bound checked after
 * building the set cannot work, because building the set is what exhausts the heap. For table T:
 *
 * <pre>
 *   reached(T) = Σ over inputs i [ (i is mapped ? params mapped into i : 0)
 *                                + (i is virtual ? reached(i) : 0) ]
 * </pre>
 *
 * <p>Memoized over the DAG this is linear in edges and allocates one {@code Long} per table.
 *
 * <p><strong>ENTRIES, not routes.</strong> {@code scopeKey()} is {@code table + " via " + path}, so
 * several params reached at one (table, path) share a route: entries ≥ routes. Counting routes exactly
 * would require the path partition, i.e. materialising what this exists to avoid. Entries are the
 * larger quantity and the one that bounds memory, so the bound is stated in entries and is a
 * conservative bound on routes.
 *
 * <p>It is also an upper bound in one more way: {@code reach} drops a mapped param whose input does not
 * declare it, and this counts it. That is the fail-closed direction, and exact for any document that
 * reconciles, since §5a refuses a map naming a param an input lacks.
 */
final class VirtualScopeReach {

    /**
     * The most scope entries one served table may reach.
     *
     * <p>Justified by what consumes an entry, not by a round number:
     *
     * <ul>
     *   <li>one {@code Reached} record per entry, each holding a path String, held for the whole
     *       activation in {@code VirtualScopeContract.Table.reached};
     *   <li>{@code Table.routes()} builds a map over EVERY entry on every contract comparison — once
     *       per table per republish, from {@code republishContract};
     *   <li>{@code resolve} walks every entry on every scoped SUBSCRIBE.
     * </ul>
     *
     * <p>At this cap those are ~0.2MB of records per table and a 1,024-entry map per comparison: dull,
     * which is the point. Every document in this repo reaches ZERO entries — the three bundled ones
     * (`dev-harness.json`, `demo.json`, `demo-system.json`) declare no virtual params at all — so the
     * headroom over anything real is total, and this sits ~48x below the 49,149 that is already slow.
     * In lattice terms it is about ten diamond levels, which takes deliberate construction to write.
     *
     * <p>Not fenced by {@code metadataVersion}, unlike a semantic rule. This is a pathology bound, and
     * the precedent for those is {@code MetadataValidator}'s {@code MAX_LAYOUT_DEPTH}/
     * {@code MAX_LAYOUT_NODES} (#73), which are unfenced for the same reason: a resource guard a
     * document can decline by declaring an older version is not a guard.
     */
    static final long MAX_REACHED_ENTRIES = 1_024;

    private VirtualScopeReach() {
    }

    /**
     * How many entries {@code table} reaches, SATURATING at {@link #MAX_REACHED_ENTRIES}.
     *
     * <p>Saturation is not tidiness. The true count doubles per diamond level, so it passes
     * {@code Long.MAX_VALUE} at 62 levels — a document of 186 tables — and a wrapped sum can land
     * BELOW the cap and publish the very thing the cap refuses. Addition stops at the cap instead, so
     * the answer is "at least the cap" and the comparison is monotone.
     *
     * @param table   the table to count
     * @param served  every virtual table compiled so far; an id absent from it is physical or unserved
     * @param memo    per-table counts, reused across calls within one parse
     */
    static long reachedEntries(final String table,
            final Map<String, VirtualTableCatalog.Compiled> served, final Map<String, Long> memo) {
        return count(table, served, memo, new java.util.LinkedHashSet<>());
    }

    private static long count(final String table,
            final Map<String, VirtualTableCatalog.Compiled> served, final Map<String, Long> memo,
            final Set<String> inProgress) {
        final Long cached = memo.get(table);
        if (cached != null) {
            return cached;
        }
        final VirtualTableCatalog.Compiled compiled = served.get(table);
        if (compiled == null) {
            return 0L;   // physical, or not yet resolved — it contributes no entries of its own
        }
        if (!inProgress.add(table)) {
            return 0L;   // a cycle the parser refuses separately; cut, as `canonicalReach` does
        }
        final Map<String, Map<String, VirtualScopes.Supplied>> byInput = compiled.scopes().byInput();
        // The UNION of the two sets `reach` iterates — its unmapped-input loop and its byInput loop.
        // A `paramMap` key outside `immediateInputs` is refused today ("this stage does not read 'x'"),
        // so the union equals `immediateInputs`; relying on that would be a citation rather than a
        // proof, and a stray VIRTUAL key would make `reach` add a whole sub-walk this missed —
        // under-counting, which is the fail-OPEN direction. One `addAll` makes it structural.
        //
        // UNCOVERED, not passing: deleting this `addAll` reddens nothing, because no document that
        // parses can carry such a key. It is discharged by mirroring `reach`'s iteration set rather
        // than by a test, and it stays correct if that refusal is ever relaxed.
        final Set<String> inputs = new java.util.LinkedHashSet<>(compiled.immediateInputs());
        inputs.addAll(byInput.keySet());
        long total = 0L;
        for (final String input : inputs) {
            final Map<String, VirtualScopes.Supplied> supplied = byInput.get(input);
            if (supplied != null) {
                total = saturatingAdd(total, supplied.size());
            }
            if (served.containsKey(input)) {
                total = saturatingAdd(total, count(input, served, memo, inProgress));
            }
            if (total >= MAX_REACHED_ENTRIES) {
                break;   // already over; the exact value past the cap is of no interest to anyone
            }
        }
        inProgress.remove(table);
        memo.put(table, total);
        return total;
    }

    private static long saturatingAdd(final long running, final long more) {
        final long sum = running + more;
        return sum < 0 || sum > MAX_REACHED_ENTRIES ? MAX_REACHED_ENTRIES : sum;
    }
}
