/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which subscriptions a claim change invalidates, and which it must NOT (#197).
 *
 * <p>Unit-level with no socket, which is the whole reason this is its own class. The two directions
 * matter differently: a subscription missed here keeps streaming rows scoped by a claim value the
 * session no longer has, and a subscription dropped here needlessly is a panel that reloads for no
 * reason — so every case states which it is asserting.
 */
final class InjectedClaimsTest {

    /** Records the drops a sweep performed, so a test can assert what was torn down. */
    private static final class Recorder {
        private final List<Integer> dropped = new ArrayList<>();
        private final Set<Integer> live;

        Recorder(final Set<Integer> liveSubIds) {
            this.live = new java.util.LinkedHashSet<>(liveSubIds);
        }

        boolean drop(final int subId) {
            dropped.add(subId);
            return live.remove(subId);
        }
    }

    private static final Map<Integer, String> TABLES = new LinkedHashMap<>(Map.of(
            1, "positions", 2, "orders", 3, "trades"));

    private static InjectedClaims tracking(final Map<Integer, Set<String>> bySub) {
        final InjectedClaims claims = new InjectedClaims();
        bySub.forEach(claims::record);
        return claims;
    }

    private static List<DroppedSub> sweep(final InjectedClaims claims, final Set<String> changed,
            final List<DroppedSub> denied, final Recorder recorder) {
        return claims.dropChanged(changed, denied, List.of(1, 2, 3), TABLES::get, recorder::drop);
    }

    @Test
    void aSubscriptionScopedByAChangedClaimIsDropped() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        final List<DroppedSub> dropped = sweep(claims, Set.of("desk"), List.of(), recorder);

        assertEquals(List.of(new DroppedSub(1, "positions")), dropped);
        assertEquals(List.of(1), recorder.dropped, "and it was actually torn down, not just reported");
    }

    @Test
    void aSubscriptionWithNoPrincipalParamsIsUntouched() {
        // The common case, and the reason "absent means no claims" has to be safe: almost every
        // subscription has no entry at all.
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        sweep(claims, Set.of("desk"), List.of(), recorder);

        assertTrue(!recorder.dropped.contains(2) && !recorder.dropped.contains(3),
                "a subscription that was never scoped by a claim must not be dropped");
    }

    @Test
    void aSubscriptionScopedByADifferentClaimIsUntouched() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk"), 2, Set.of("region")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        final List<DroppedSub> dropped = sweep(claims, Set.of("desk"), List.of(), recorder);

        assertEquals(List.of(new DroppedSub(1, "positions")), dropped,
                "only the subscription scoped by the claim that MOVED");
    }

    @Test
    void oneOfSeveralClaimsMovingIsEnough() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("tenant", "desk")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        assertEquals(List.of(new DroppedSub(1, "positions")),
                sweep(claims, Set.of("desk"), List.of(), recorder),
                "a scope is a tuple: one component moving makes the whole scope wrong");
    }

    @Test
    void noClaimsChangedDropsNothing() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        assertEquals(List.of(), sweep(claims, Set.of(), List.of(), recorder));
        assertEquals(List.of(), recorder.dropped,
                "an unchanged refresh must not tear down a single subscription");
    }

    /**
     * UNAUTHORIZED wins: a subscription the authorization sweep already denied is NOT also reported
     * stale.
     *
     * <p>One token can move roles and claims together, and both passes run unconditionally. The
     * client makes the first terminal reject terminal — it deletes the subscription from its own
     * maps — so two rejects for one sub id means the behaviour depends on emission order: a denial
     * that never reloads, or a reload that re-subscribes and is then denied.
     */
    @Test
    void aSubscriptionAlreadyDeniedIsNotAlsoReportedStale() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk"), 2, Set.of("desk")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        final List<DroppedSub> dropped = sweep(claims, Set.of("desk"),
                List.of(new DroppedSub(1, "positions")), recorder);

        assertEquals(List.of(new DroppedSub(2, "orders")), dropped,
                "sub 1 was denied by the role sweep, so it must not get a second terminal reject");
        assertEquals(List.of(2), recorder.dropped,
                "...and must not be dropped twice either");
    }

    @Test
    void aForgottenSubscriptionIsNoLongerAffected() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk")));
        claims.forget(1);
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        assertEquals(List.of(), sweep(claims, Set.of("desk"), List.of(), recorder),
                "an unsubscribed id must not be dropped again on the next claim change");
    }

    /**
     * Re-recording a reused sub id clears what it was scoped by before.
     *
     * <p>A re-SUBSCRIBE moves a live sub id from a scoped table to a plain one WITHOUT going through
     * the drop path, so the commit has to record over it. Recording an empty set is how the
     * "no principal params" branch does that.
     */
    @Test
    void reRecordingAReusedSubIdClearsItsOldClaimSet() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk")));
        claims.record(1, Set.of());   // re-SUBSCRIBE to a table with no principal params
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        assertEquals(List.of(), sweep(claims, Set.of("desk"), List.of(), recorder),
                "a reused sub id must not inherit the claim set of the table it used to be on");
    }

    /**
     * What a MISSED commit branch looks like — the hazard the every-branch rule exists for.
     *
     * <p>Deliberately asserts the BAD outcome, because that is the only way to pin why the rule is
     * needed: sub 1 is live and has been reused, nothing recorded over it, and a claim change now
     * tears down a subscription that is not scoped by that claim at all. Note this is NOT what
     * {@code record}'s empty-set removal guards — a stored empty set would match nothing and drop
     * nothing. Only recording on every branch prevents this.
     */
    @Test
    void aReusedSubIdKeepsAStaleClaimSetIfNothingRecordsOverIt() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        assertEquals(List.of(new DroppedSub(1, "positions")),
                sweep(claims, Set.of("desk"), List.of(), recorder),
                "a stale claim set DOES drop a reused subscription — which is why the subscribe "
                        + "commit records on every branch, including the one with no claims");
    }

    @Test
    void clearRemovesEverything() {
        final InjectedClaims claims = tracking(Map.of(1, Set.of("desk"), 2, Set.of("region")));
        claims.clear();
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        assertEquals(List.of(), sweep(claims, Set.of("desk", "region"), List.of(), recorder));
    }

    @Test
    void aSubIdNotInTheLiveSetIsNeverDropped() {
        // The lock rule made concrete: this map must not be the thing that decides a subscription
        // exists. Sub 9 has a claim record but is not live, so it cannot be resurrected into a drop.
        final InjectedClaims claims = tracking(Map.of(9, Set.of("desk")));
        final Recorder recorder = new Recorder(Set.of(1, 2, 3));

        assertEquals(List.of(), claims.dropChanged(Set.of("desk"), List.of(),
                List.of(1, 2, 3), TABLES::get, recorder::drop),
                "only ids the caller supplied as live may be dropped");
    }
}
