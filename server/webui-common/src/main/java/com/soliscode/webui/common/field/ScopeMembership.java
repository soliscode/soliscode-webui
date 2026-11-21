/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Whether a ROW belongs to a scope, and whether it may be evicted — the rules two separate stores both
 * need (#242).
 *
 * <p>The host's {@code LastValueCache} and the UI server's {@code MaterializedTable} are different
 * objects in different modules, and {@code webui-view-engine} cannot depend on
 * {@code webui-plugin-host}. Both evict by scope, so without a shared home the rule would exist twice —
 * and this one has three load-bearing parts that are easy to get subtly different:
 *
 * <ul>
 *   <li>the COMPARISON is {@link ScopeValues#matches}, not {@code equals}: a scope's decimal is
 *       canonical and a row's carries the source's scale (#186), so {@code 0.50} and {@code 0.5} are
 *       one scope;</li>
 *   <li>an ABSENT column is out of scope, never "no opinion" — the fail-closed direction, and what
 *       makes a mis-keyed scope (ids where columns were meant) empty a panel instead of silently
 *       admitting everything;</li>
 *   <li>a row carrying NONE of the param columns is UNATTRIBUTABLE and must never be evicted, however
 *       the caller phrases its question. It belongs to no scope, so "not in any demanded scope" is true
 *       of it — and acting on that would delete data nobody can attribute, which
 *       {@code LastValueCache.evictScope} already calls "the worse of the two failures".</li>
 * </ul>
 *
 * <p>Scopes here are keyed by row COLUMN, never by param id. A caller holding id-keyed scopes re-keys
 * first with {@link #byColumn}.
 */
public final class ScopeMembership {

    private ScopeMembership() {
    }

    /**
     * Whether {@code row} is a member of {@code scopeByColumn}.
     *
     * <p>An EMPTY scope matches every row — "the whole table", which is right for a table that
     * declares no params. Callers for whom that would be catastrophic (an eviction, where it would mean
     * "clear the table") must refuse the empty scope themselves rather than relying on this.
     *
     * @param row the row, or a partial one; a column it lacks is out of scope
     * @param scopeByColumn the scope's values, keyed by row column
     * @return {@code true} if every column the scope names holds a matching value in {@code row}
     *     ({@link ScopeValues#matches}); {@code true} for an empty scope
     */
    public static boolean inScope(final FieldMap row, final FieldMap scopeByColumn) {
        for (final String column : scopeByColumn.columns()) {
            final Object scopeValue = Objects.requireNonNull(scopeByColumn.get(column),
                    "a FieldMap holds no null values, and column comes from its own columns()");
            if (!ScopeValues.matches(row.get(column), scopeValue)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code row} is a member of ANY of {@code scopesByColumn}; false for an empty collection.
     *
     * @param row the row, or a partial one
     * @param scopesByColumn the scopes, each keyed by row column
     * @return {@code true} if {@link #inScope} holds for at least one of the scopes
     */
    public static boolean inAnyScope(final FieldMap row, final Collection<FieldMap> scopesByColumn) {
        for (final FieldMap scope : scopesByColumn) {
            if (inScope(row, scope)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code row} can be attributed to a scope at all — i.e. it carries every param column.
     *
     * <p>ADR-0035 §3 requires each param to be a column so a row's scope is derivable from it. A row
     * that omits one belongs to no scope, and that is a plugin bug rather than a licence to delete it.
     *
     * @param row the row
     * @param paramColumns the row columns that carry the table's params
     * @return {@code true} if {@code row} holds a value in every one of {@code paramColumns}
     */
    public static boolean attributable(final FieldMap row, final List<String> paramColumns) {
        for (final String column : paramColumns) {
            if (row.get(column) == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code row} should be dropped because nothing demands its scope any more.
     *
     * <p>The UI-server shape: there is no "released" scope to name, only the set still demanded. An
     * unattributable row is kept — see the class javadoc.
     *
     * @param row the row held, merged in full
     * @param paramColumns the row columns that carry the table's params
     * @param demandedByColumn the scopes still demanded, each keyed by row column
     * @return {@code true} if {@code row} is attributable and in none of {@code demandedByColumn}
     */
    public static boolean evictable(final FieldMap row, final List<String> paramColumns,
            final Collection<FieldMap> demandedByColumn) {
        return attributable(row, paramColumns) && !inAnyScope(row, demandedByColumn);
    }

    /**
     * Whether a row being ADMITTED should be refused: it must be attributable AND in a demanded scope.
     *
     * <p><strong>This is not the negation of {@link #evictable}</strong>, and the difference is the
     * whole point. Both fail closed, in OPPOSITE directions, because the two mistakes are not the same
     * mistake:
     *
     * <pre>
     *   inadmissible = !attributable || !inAnyScope
     *   evictable    =  attributable &amp;&amp; !inAnyScope
     * </pre>
     *
     * They agree on every attributable row and disagree on exactly one case — the UNATTRIBUTABLE row,
     * which is inadmissible but not evictable. Admitting one CREATES data in a scope nobody can name,
     * and a subscriber scoped by a SUBSET of the params will then receive it: a row carrying
     * {@code tenant=t2} but no {@code dir} matches a {@code {tenant:t2}} subscription, because
     * {@link #inScope} only examines the columns the scope names. Deleting one DESTROYS data nobody can
     * attribute, which {@code LastValueCache.evictScope} calls "the worse of the two failures". So a row
     * that cannot be attributed is refused at the door and kept once inside.
     *
     * <p>This is the UI-store half of the rule the host applies in {@code SourceIngestBridge}, whose
     * {@code unattributable} is {@code missingParam(...) || outOfScope(..., requireEvery)} for an upsert
     * and for an insert-shaped patch. The two stores must draw the same line: the host already drops
     * these, so one reaching a store means the two ends disagree about the table's params, and the
     * lenient side is the one that ends up serving a row to a scope that cannot own it (#210 is the same
     * divergence in the conformance kit).
     *
     * <p>Callers judging an UPDATE to a row they already hold should ask {@link #evictable} about the
     * MERGED row instead — a held row has already passed this door, and a patch carries only what
     * changed.
     *
     * @param row the row being admitted
     * @param paramColumns the row columns that carry the table's params
     * @param demandedByColumn the scopes demanded, each keyed by row column
     * @return {@code true} if {@code row} is unattributable or in none of {@code demandedByColumn}
     */
    public static boolean inadmissible(final FieldMap row, final List<String> paramColumns,
            final Collection<FieldMap> demandedByColumn) {
        return !attributable(row, paramColumns) || !inAnyScope(row, demandedByColumn);
    }

    /**
     * Re-key a scope from param IDS to row COLUMNS.
     *
     * <p>A value travels by param id — that is what demand names and what a plugin declares — while a
     * ROW carries it in a column, which metadata lets differ. Everything that examines rows must ask by
     * column, and a mis-keyed fence DROPS rows rather than admitting them all, so this is the worst
     * place for the rule to exist twice.
     *
     * <p>It is still twice. {@code SourceRuntime.byColumn} in the host is a second implementation —
     * semantically identical today, pass-through rule and empty early-out included — and this helper
     * did NOT collapse it; it only stopped #242's fence from becoming a third. There is no module
     * obstacle to collapsing it ({@code webui-plugin-host} already depends on this module), so the
     * honest statement is that one copy remains and this javadoc is not a claim that it does not.
     *
     * <p>A param the map does not name is passed through unchanged rather than dropped, exactly as the
     * host does: it cannot match a row either way, and discarding it would turn a caller's mistake into
     * an unexplained empty result instead of a visible one.
     *
     * @param scopeById  the scope, keyed by param id
     * @param columnById param id → row column, for the params the table declares
     * @return the scope keyed by row column; {@code scopeById} itself when either map is empty
     */
    public static FieldMap byColumn(final FieldMap scopeById,
            final Map<String, String> columnById) {
        if (scopeById.size() == 0 || columnById.isEmpty()) {
            return scopeById;
        }
        final FieldMap.Builder out = FieldMap.builder();
        for (final String id : scopeById.columns()) {
            out.put(columnById.getOrDefault(id, id), Objects.requireNonNull(scopeById.get(id),
                    "a FieldMap holds no null values, and id comes from its own columns()"));
        }
        return out.build();
    }
}
