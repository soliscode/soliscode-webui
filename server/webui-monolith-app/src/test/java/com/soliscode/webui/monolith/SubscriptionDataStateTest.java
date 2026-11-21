/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.plugin.host.ScopeState;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The three-valued answer, exhaustively (ADR-0035 slice 5c-ii).
 *
 * <p>This is where the slice's decision lives, which is why it is a pure function and why this test
 * enumerates rather than samples: the design gate re-derived the case analysis three times and found
 * a wrong answer in it twice — once where an unserved table asserted wholeness, once where an
 * unknown suppressed a truncation something had actually reported.
 *
 * <p>The mapping to the wire is the part to keep in mind while reading: {@code Optional.of(false)}
 * is a frame the per-sub suppression usually eats, {@code Optional.of(true)} is the badge, and
 * {@code Optional.empty()} is SILENCE — which is not "nothing is wrong", it is "keep what you hold".
 */
class SubscriptionDataStateTest {

    private static final String PULL = "files";
    private static final String PUSH = "prices";
    private static final String STRANGER = "gone";

    private final Map<String, DeclaredFeed> feeds = new HashMap<>(Map.of(
            PULL, new DeclaredFeed(DeclaredFeed.MODE_SNAPSHOT, 200),
            PUSH, new DeclaredFeed(DeclaredFeed.MODE_SUBSCRIBE, 0)));
    private final Map<TableScope, ScopeState> states = new HashMap<>();

    private SubscriptionDataState.DataState answer(final VirtualScopeContract.Reads reads) {
        return SubscriptionDataState.of(reads, table -> Optional.ofNullable(feeds.get(table)),
                scope -> Optional.ofNullable(states.get(scope)));
    }

    private static VirtualScopeContract.Reads reads(final boolean unresolved, final String... tables) {
        final Set<TableScope> scopes = new LinkedHashSet<>();
        for (final String table : tables) {
            scopes.add(TableScope.unscoped(table));
        }
        return new VirtualScopeContract.Reads(scopes, unresolved ? Set.of(PULL) : Set.of());
    }

    /**
     * A truncation and an unknown are BOTH reported — there is no precedence any more (3b-i).
     *
     * <p>With one boolean the cascade had to rank them, and ranking lost half the answer: it said
     * "not pending" whenever a truncation won. A truncated prefix beside an input that has not
     * spoken is both, and a client deciding whether zero rows are final needs to know it.
     */
    @Test
    void aTruncationAndAnUnknownAreBOTHReported() {
        states.put(TableScope.unscoped(PULL), ScopeState.TRUNCATED);
        feeds.put(STRANGER, null);

        assertEquals(new SubscriptionDataState.DataState(true, true),
                answer(reads(true, PULL, STRANGER)),
                "an unresolvable route AND an unclassifiable table, beside a real truncation");
        assertEquals(new SubscriptionDataState.DataState(true, true),
                answer(reads(false, PULL, STRANGER)),
                "the unclassifiable table alone is still an unknown");
    }

    @Test
    void wholenessDoesNOTBeatAnUnknown() {
        states.put(TableScope.unscoped(PULL), ScopeState.COMPLETE);
        final TableScope second = new TableScope(PULL, FieldMap.builder().put("dir", "/etc").build());

        // The second scope is read and has never answered. Saying `false` here would clear a
        // truncation on the authority of a source that has not spoken.
        assertEquals(new SubscriptionDataState.DataState(false, true), SubscriptionDataState.of(
                new VirtualScopeContract.Reads(Set.of(TableScope.unscoped(PULL), second), Set.of()),
                table -> Optional.ofNullable(feeds.get(table)),
                scope -> Optional.ofNullable(states.get(scope))));

        states.put(second, ScopeState.COMPLETE);
        assertEquals(SubscriptionDataState.DataState.WHOLE, SubscriptionDataState.of(
                new VirtualScopeContract.Reads(Set.of(TableScope.unscoped(PULL), second), Set.of()),
                table -> Optional.ofNullable(feeds.get(table)),
                scope -> Optional.ofNullable(states.get(scope))));
    }

    @Test
    void unreadAndAbsentAreTheSameAnswerToThisQuestion() {
        final SubscriptionDataState.DataState unknown = new SubscriptionDataState.DataState(false, true);
        assertEquals(unknown, answer(reads(false, PULL)), "absent: nothing holds the scope");
        states.put(TableScope.unscoped(PULL), ScopeState.UNREAD);
        assertEquals(unknown, answer(reads(false, PULL)), "UNREAD: nothing has looked");
        states.put(TableScope.unscoped(PULL), ScopeState.COMPLETE);
        assertEquals(SubscriptionDataState.DataState.WHOLE, answer(reads(false, PULL)),
                "...and then something looks");
    }

    @Test
    void aPushScopeIsIGNORABLEAndNotUnknown() {
        states.put(TableScope.unscoped(PULL), ScopeState.COMPLETE);

        // A push stream materialises nothing, so it has nothing to say about truncation. Counting it
        // as unknown would mean a virtual table over one push input could never clear a truncation
        // again — which is why the classifier has to distinguish "push" from "cannot say".
        assertEquals(SubscriptionDataState.DataState.WHOLE, answer(reads(false, PULL, PUSH)));
    }

    @Test
    void aTableThisActivationCannotCLASSIFYIsUnknown() {
        states.put(TableScope.unscoped(PULL), ScopeState.COMPLETE);

        // The defect a BOOLEAN classifier has: it answers `false` for a push table, for one this
        // host does not serve, for a virtual id and for a source not yet reconciled, and only the
        // first is ignorable. Absent must not read as push.
        assertEquals(new SubscriptionDataState.DataState(false, true), answer(reads(false, PULL, STRANGER)));
    }

    @Test
    void anUNRESOLVEDRouteIsUnknownRatherThanAbsent() {
        states.put(TableScope.unscoped(PULL), ScopeState.COMPLETE);

        // A route whose params are not all supplied is DROPPED by the resolver, because a partial
        // scope is a different demand rather than a narrower one. That fails closed for demand and
        // OPEN here — a dropped route is a truncated input that quietly stops participating — so the
        // resolver reports it and it lands in case 3.
        assertEquals(SubscriptionDataState.DataState.WHOLE, answer(reads(false, PULL)));
        assertEquals(new SubscriptionDataState.DataState(false, true), answer(reads(true, PULL)));
    }

    @Test
    void readingNoPullScopeAtAllIsWHOLEAndNotSilence() {
        // Vacuously "nothing unknown". It matters that this is `false` and not empty: the per-sub
        // suppression turns `false` into silence for a client that was never told anything (4c's
        // push-table rule, kept without a special case) and into a CLEAR for one still holding a
        // truncation from before an activation left it reading no pull scope. "No opinion" here
        // would strand that client on a badge nothing can take back.
        assertEquals(SubscriptionDataState.DataState.WHOLE, answer(reads(false, PUSH)));
        assertEquals(SubscriptionDataState.DataState.WHOLE, answer(reads(false)));
    }

    @Test
    void readingNothingNAMEABLEIsPENDINGAndNotWholeness() {
        // NEITHER: a virtual id no adapter has heard of, held by a session whose fence has not
        // landed. An EMPTY read set is vacuously whole; this is not an empty read set, and telling
        // such a subscription its rows are complete is the fail-open direction.
        assertEquals(new SubscriptionDataState.DataState(false, true), answer(null),
                "nothing NAMEABLE is pending — it cannot say, which is not the same as whole");
        assertEquals(SubscriptionDataState.DataState.WHOLE, answer(reads(false)),
                "...and an EMPTY read set is vacuously whole, which the null must not collapse into");
    }
}
