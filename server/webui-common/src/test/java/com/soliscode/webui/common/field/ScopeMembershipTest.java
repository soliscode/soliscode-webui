/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scope-membership rules, tested in the module that OWNS them (#242).
 *
 * <p>Tested here rather than through either store because all three consumers are in other modules —
 * {@code MaterializedTable} in {@code webui-view-engine}, {@code LastValueCache} in
 * {@code webui-plugin-host}, {@code MarketDataBackend} in {@code webui-monolith-app} — so every
 * exerciser was one or two modules away and this class was credited ZERO coverage by its own module's
 * gate. A rule whose only tests live downstream is a rule that can be broken without any suite that
 * builds with it going red.
 *
 * <p>The cases are chosen around the three directions the class javadoc calls load-bearing, plus the
 * one that is a landmine for callers: {@link ScopeMembership#evictable} answers TRUE for every row when
 * there are no param columns, so the guard belongs to the caller.
 */
final class ScopeMembershipTest {

    private static final List<String> DIR_AND_DEPTH = List.of("dir", "depth");

    private static FieldMap row(final String dir, final long depth) {
        return FieldMap.builder().string("dir", dir).int64("depth", depth).build();
    }

    private static FieldMap scope(final String dir) {
        return FieldMap.builder().string("dir", dir).build();
    }

    // ---- inScope -------------------------------------------------------------------------------

    /** The comparison is {@code matches}, not {@code equals}: a row carries the source's scale (#186). */
    @Test
    void aRowMatchesAScopeValueSpelledAtADifferentScale() {
        final FieldMap tickScope = FieldMap.builder()
                .put("tick", ScopeValues.canonical(new BigDecimal("0.5")))
                .build();
        final FieldMap stored = FieldMap.builder().decimal("tick", new BigDecimal("0.50")).build();

        assertTrue(ScopeMembership.inScope(stored, tickScope),
                "0.50 and a canonical 0.5 are ONE scope — equals would say no and empty the panel");
    }

    /**
     * An ABSENT column is OUT of scope, not "no opinion".
     *
     * <p>The fail-closed direction, and the one that makes a mis-keyed scope visibly empty a panel
     * rather than silently admit every row.
     */
    @Test
    void aRowMissingTheScopedColumnIsOutOfScope() {
        final FieldMap noDir = FieldMap.builder().int64("depth", 1).build();

        assertFalse(ScopeMembership.inScope(noDir, scope("/a")),
                "an absent column must fail closed");
    }

    /** The loop is over the SCOPE's columns, so a row carrying MORE than the scope names still matches. */
    @Test
    void aRowWithColumnsTheScopeDoesNotNameIsStillInScope() {
        assertTrue(ScopeMembership.inScope(row("/a", 7), scope("/a")),
                "iterating the ROW's columns instead would make a wide row match no scope at all");
    }

    /** "The whole table" — right for a table declaring no params, catastrophic for an eviction. */
    @Test
    void anEmptyScopeMatchesEveryRow() {
        assertTrue(ScopeMembership.inScope(row("/a", 1), FieldMap.empty()));
        assertTrue(ScopeMembership.inScope(FieldMap.empty(), FieldMap.empty()));
    }

    /**
     * The SUBSET relation, which is why "a row belongs to one scope" is false (#239).
     *
     * <p>{@code {dir}} admits strictly more rows than {@code {dir,depth}}, so one row is a member of
     * both. An eviction that assumed a single owning scope would drop rows another scope still holds.
     */
    @Test
    void oneRowBelongsToBothANarrowAndAWiderScope() {
        final FieldMap deep = row("/a", 1);
        final FieldMap dirOnly = scope("/a");
        final FieldMap dirAndDepth = FieldMap.builder().string("dir", "/a").int64("depth", 1).build();

        assertTrue(ScopeMembership.inScope(deep, dirOnly));
        assertTrue(ScopeMembership.inScope(deep, dirAndDepth));
        assertTrue(ScopeMembership.inAnyScope(deep, Set.of(dirOnly, dirAndDepth)));
    }

    // ---- inAnyScope ----------------------------------------------------------------------------

    /** Not the first: the loop has to keep looking, or demand beyond one scope is ignored. */
    @Test
    void aRowMatchingTheSECONDScopeIsInAnyScope() {
        assertTrue(ScopeMembership.inAnyScope(row("/b", 1), List.of(scope("/a"), scope("/b"))));
    }

    @Test
    void aRowMatchingNoScopeIsInNone() {
        assertFalse(ScopeMembership.inAnyScope(row("/c", 1), List.of(scope("/a"), scope("/b"))));
    }

    /**
     * An EMPTY collection is false — "nothing is demanded", not "everything is".
     *
     * <p>Note the asymmetry with an empty SCOPE, which matches everything: the empty scope is one scope
     * constraining nothing, while the empty COLLECTION is no scopes at all. Getting these the same way
     * round would invert an eviction.
     */
    @Test
    void noScopesAtAllMatchesNothing() {
        assertFalse(ScopeMembership.inAnyScope(row("/a", 1), List.of()),
                "and an empty scope SET is the opposite of an empty scope");
        assertTrue(ScopeMembership.inScope(row("/a", 1), FieldMap.empty()));
    }

    // ---- attributable --------------------------------------------------------------------------

    @Test
    void aRowCarryingEveryParamColumnIsAttributable() {
        assertTrue(ScopeMembership.attributable(row("/a", 1), DIR_AND_DEPTH));
    }

    @Test
    void aRowOmittingAnyParamColumnIsNotAttributable() {
        final FieldMap noDepth = FieldMap.builder().string("dir", "/a").build();

        assertFalse(ScopeMembership.attributable(noDepth, DIR_AND_DEPTH),
                "ADR-0035 §3 makes every param a column; a row omitting one is a plugin bug");
        assertFalse(ScopeMembership.attributable(FieldMap.empty(), DIR_AND_DEPTH));
    }

    @Test
    void everyRowIsAttributableWhenThereAreNoParamColumns() {
        assertTrue(ScopeMembership.attributable(FieldMap.empty(), List.of()),
                "vacuously — see evictableIsTrueForEveryRowWhenThereAreNoParamColumns");
    }

    // ---- evictable -----------------------------------------------------------------------------

    /** The #242 fix itself: a row whose scope nothing demands any more. */
    @Test
    void anAttributableRowNoDemandedScopeHoldsIsEvictable() {
        assertTrue(ScopeMembership.evictable(row("/released", 1), DIR_AND_DEPTH, Set.of(scope("/kept"))));
    }

    @Test
    void anAttributableRowADemandedScopeStillHoldsIsKept() {
        assertFalse(ScopeMembership.evictable(row("/kept", 1), DIR_AND_DEPTH,
                Set.of(scope("/kept"), scope("/other"))));
    }

    /**
     * The UNATTRIBUTABLE row is kept even though no scope holds it — "the worse of the two failures".
     *
     * <p>It belongs to no scope, so "in no demanded scope" is TRUE of it, and acting on that deletes
     * data nobody can attribute. The {@code &&} order is what makes this hold, so this is the case that
     * fails if the conjunction is ever flipped to an {@code ||} or the attributable term dropped.
     */
    @Test
    void anUnattributableRowIsNeverEvictable() {
        final FieldMap noDepth = FieldMap.builder().string("dir", "/released").build();

        assertFalse(ScopeMembership.inAnyScope(noDepth, Set.of(scope("/kept"))),
                "premise: nothing demanded holds it");
        assertFalse(ScopeMembership.evictable(noDepth, DIR_AND_DEPTH, Set.of(scope("/kept"))),
                "and it is still kept, because it cannot be attributed to the released scope either");
        assertFalse(ScopeMembership.evictable(noDepth, DIR_AND_DEPTH, Set.of()),
                "including when NOTHING is demanded");
    }

    /**
     * THE LANDMINE: with no param columns every row is evictable, including under empty demand.
     *
     * <p>Asserted rather than guarded here because the guard cannot live in this method — an unscoped
     * table legitimately has no param columns, and "evict everything" is the right answer for a caller
     * that has genuinely released a scope while being catastrophic for one that is merely unscoped. Both
     * {@code evictable} call sites in {@code MaterializedTable} return early on
     * {@code paramColumns.isEmpty()} before reaching it ({@code scopeDemand} and {@code undemanded});
     * {@code LastValueCache} never calls it. This case exists so that enumeration is visible from the
     * rule's own tests rather than resting on two callers remembering.
     */
    @Test
    void evictableIsTrueForEveryRowWhenThereAreNoParamColumns() {
        assertTrue(ScopeMembership.evictable(row("/a", 1), List.of(), Set.of()),
                "no param columns + nothing demanded = every row evictable; the CALLER must guard");
        assertTrue(ScopeMembership.evictable(FieldMap.empty(), List.of(), Set.of()));
    }

    // ---- inadmissible, and how it differs from evictable ---------------------------------------

    @Test
    void aRowInADemandedScopeIsAdmissible() {
        assertFalse(ScopeMembership.inadmissible(row("/kept", 1), DIR_AND_DEPTH, Set.of(scope("/kept"))));
    }

    @Test
    void aRowInNoDemandedScopeIsInadmissible() {
        assertTrue(ScopeMembership.inadmissible(row("/nope", 1), DIR_AND_DEPTH, Set.of(scope("/kept"))));
        assertTrue(ScopeMembership.inadmissible(row("/nope", 1), DIR_AND_DEPTH, Set.of()),
                "including when nothing at all is demanded");
    }

    /**
     * THE case the two rules disagree on, which is the reason there are two of them.
     *
     * <p>An unattributable row is inadmissible AND not evictable: refused at the door, kept once
     * inside. Collapsing either into the negation of the other reintroduces one of the two defects —
     * admitting a row no scope can own, or deleting data nobody can attribute.
     */
    @Test
    void anUnattributableRowIsInadmissibleYetNotEvictable() {
        final FieldMap noDepth = FieldMap.builder().string("dir", "/a").build();

        assertTrue(ScopeMembership.inadmissible(noDepth, DIR_AND_DEPTH, Set.of(scope("/a"))),
                "it matches the demanded scope on the column it DOES carry, and is still refused");
        assertFalse(ScopeMembership.evictable(noDepth, DIR_AND_DEPTH, Set.of(scope("/a"))),
                "and the same row, already held, is never evicted");
    }

    /**
     * Why admitting it would be unsafe, made concrete: a SUBSET-scoped subscriber would receive it.
     *
     * <p>{@code inScope} examines only the columns the scope names, so a {@code {dir}} subscription
     * matches a row with no {@code depth} at all. That is the delivery an admitted unattributable row
     * produces, and the reason the door is the strict side.
     */
    @Test
    void anUnattributableRowWouldBeDeliveredToASubsetScopedSubscriber() {
        final FieldMap noDepth = FieldMap.builder().string("dir", "/a").build();

        assertTrue(ScopeMembership.inScope(noDepth, scope("/a")),
                "pinning the hazard: a subset scope matches it, which is why it must not get in");
    }

    @Test
    void theTwoRulesAgreeOnEveryATTRIBUTABLERow() {
        final FieldMap in = row("/kept", 1);
        final FieldMap out = row("/gone", 1);
        final Set<FieldMap> demanded = Set.of(scope("/kept"));

        assertEquals(ScopeMembership.evictable(in, DIR_AND_DEPTH, demanded),
                ScopeMembership.inadmissible(in, DIR_AND_DEPTH, demanded));
        assertEquals(ScopeMembership.evictable(out, DIR_AND_DEPTH, demanded),
                ScopeMembership.inadmissible(out, DIR_AND_DEPTH, demanded),
                "they diverge ONLY on the unattributable row");
    }

    // ---- byColumn ------------------------------------------------------------------------------

    @Test
    void aScopeIsReKeyedFromParamIdsToRowColumns() {
        final FieldMap byId = FieldMap.builder().string("folder", "/a").build();

        final FieldMap byColumn = ScopeMembership.byColumn(byId, Map.of("folder", "dir"));

        assertEquals(Set.of("dir"), byColumn.columns(), "the ROW's column, not the param id");
        assertEquals("/a", byColumn.getString("dir"));
    }

    /** A param the map does not name passes through unchanged — a visible miss, not a silent drop. */
    @Test
    void anUnmappedParamIdPassesThroughUnchanged() {
        final FieldMap byId = FieldMap.builder().string("folder", "/a").string("depth", "1").build();

        final FieldMap byColumn = ScopeMembership.byColumn(byId, Map.of("folder", "dir"));

        assertEquals(Set.of("dir", "depth"), byColumn.columns(),
                "dropping the unmapped param would turn a caller's mistake into an unexplained "
                        + "empty result instead of a visible one");
        assertEquals("1", byColumn.getString("depth"));
    }

    @Test
    void anEmptyScopeOrAnEmptyMappingIsReturnedUnchanged() {
        final FieldMap byId = FieldMap.builder().string("folder", "/a").build();

        final FieldMap emptyScope = FieldMap.empty();

        assertSame(byId, ScopeMembership.byColumn(byId, Map.of()),
                "no mapping to apply");
        assertSame(emptyScope, ScopeMembership.byColumn(emptyScope, Map.of("folder", "dir")),
                "nothing to re-key");
    }
}
