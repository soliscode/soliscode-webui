/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

/**
 * Which CLAIMS each subscription's scope was injected from, and which subscriptions a claim change
 * therefore invalidates (#197).
 *
 * <p>Its own class for the reason {@link SubscriptionSweep} and {@link SubscriptionRejects} are:
 * {@code ResumableSession} sits at the 2000-line checkstyle cap, and the cap is right about this one.
 * This holds per-subscription bookkeeping and answers one question from values handed to it — no
 * socket, no session lifecycle, no locks of its own — so it is testable as the decision it is.
 *
 * <p><strong>Three rules, each one the surrounding code already paid for.</strong>
 *
 * <ul>
 *   <li><strong>Absent means "no claims", and that is safe by construction rather than by
 *       assumption.</strong> Entries are written in the same commit as {@code subScopeContracts},
 *       under the exhaustion rule below, so "no entry" cannot mean "we lost the record" — it only
 *       ever means the subscription declared no `principal` params. Without that rule the same read
 *       would be a fail-OPEN guess, which is why the rule is named here and not left implied.</li>
 *   <li><strong>Every branch of the subscribe commit must call {@link #record}.</strong> A
 *       re-SUBSCRIBE moves a live sub id from a scoped table to a plain one WITHOUT going through the
 *       drop path, so a branch that records nothing leaves the OLD claim set on the reused id and the
 *       next claim change tears down a subscription that is no longer scoped by that claim at all.
 *       That is the defect the comment on {@code subScopeContracts}' last branch commemorates, and
 *       it is pinned by {@code aReusedSubIdKeepsAStaleClaimSetIfNothingRecordsOverIt}.
 *
 *       <p>Note what does NOT carry that weight: {@link #record} removing on an empty set rather
 *       than storing one. A stored empty set would match no changed claim and drop nothing, so
 *       remove-versus-put-empty is a question of keeping the key set equal to "subscriptions a claim
 *       change can affect" — bounded work — and not of correctness. An earlier version of this
 *       javadoc claimed otherwise; the mutation that makes {@code record} put-only leaves the suite
 *       green, which is how that was found.</li>
 *   <li><strong>Written under {@code subsLock}, read under {@code lifecycleLock}.</strong> The same
 *       split {@code subScopeContracts} has, for the reason {@code SubscriptionSweep} documents: a
 *       sub id's binding and its recorded state are two writes, so this map must never be used to
 *       DISCOVER subscriptions. {@link #movedBy} is handed the live ids by its caller and only ever
 *       looks up ids it was given.</li>
 * </ul>
 *
 * <p><strong>Why a claim change is not an authorization denial.</strong> {@link SubscriptionSweep}
 * answers "what may this session no longer READ" — audited as {@code subscription.revoked} and
 * reported {@code UNAUTHORIZED}. This answers "what was scoped by a value that moved", which by doc
 * 09's criterion (§88-103) is the STRUCTURAL shape: the session may still read the table and a
 * re-subscribe succeeds, with a different scope. Routing a claim change through the sweep's result
 * would have audited a revocation that did not happen and told the client to show error text instead
 * of re-subscribing — the client sets its {@code stale} flag for {@code STALE} and nothing else.
 *
 * <p>A WITHDRAWN claim is STALE too. The session is not being denied the table; it can no longer
 * satisfy a scope the declaration requires, and the re-subscribe then refuses with the accurate
 * param-and-claim message {@code ScopeResolver} produces. Calling that a denial would write a
 * revocation audit event for a role change that never happened.
 *
 * <p><strong>UNAUTHORIZED wins, by construction and not by ordering.</strong> One token can move
 * roles AND claims, and both passes run unconditionally (#233), so a subscription can qualify for
 * both. Emitting both sends two terminal rejects for one sub id — and the client makes the FIRST one
 * terminal, deleting the subscription, so which behaviour the user got would depend on emission
 * order. The caller therefore subtracts the ids the sweep already denied: telling a client to
 * re-subscribe to something it may no longer read is both wrong and a round trip that ends in a
 * denial anyway.
 */
final class InjectedClaims {

    private final Map<Integer, Set<String>> bySub = new ConcurrentHashMap<>();

    /**
     * Put or REMOVE — never only put.
     *
     * <p>An empty set removes rather than storing one, so the key set is exactly "the subscriptions a
     * claim change can affect": the work stays proportional to the scoped subscriptions rather than
     * to all of them, and a reused sub id cannot carry a stale set forward.
     */
    void record(final int subId, final Set<String> claims) {
        if (claims.isEmpty()) {
            bySub.remove(subId);
        } else {
            bySub.put(subId, Set.copyOf(claims));
        }
    }

    void forget(final int subId) {
        bySub.remove(subId);
    }

    void clear() {
        bySub.clear();
    }

    /**
     * Drop every live subscription scoped by a claim in {@code changed}, and return what was dropped.
     *
     * <p>Takes its collaborators as functions, the way {@link SubscriptionSweep} does, so the whole
     * decision — including the UNAUTHORIZED-wins subtraction above — is testable without a session.
     * The caller holds {@code lifecycleLock}; {@code drop} is what takes {@code subsLock}.
     *
     * @param changed       claims whose value moved or was withdrawn
     * @param alreadyDenied sub ids the authorization sweep has already dropped this pass
     * @param liveSubIds    every subscription currently installed — supplied, never discovered here
     * @param tableRefOf    the table a sub id is bound to, for the reject frame
     * @param drop          deregisters one subscription; false when it was already gone
     */
    List<DroppedSub> dropChanged(final Set<String> changed, final List<DroppedSub> alreadyDenied,
            final List<Integer> liveSubIds, final IntFunction<String> tableRefOf,
            final IntPredicate drop) {
        final Set<Integer> denied = new LinkedHashSet<>();
        for (final DroppedSub sub : alreadyDenied) {
            denied.add(sub.subId());
        }
        final List<DroppedSub> dropped = new ArrayList<>();
        for (final DroppedSub affected : movedBy(changed, liveSubIds, tableRefOf)) {
            if (!denied.contains(affected.subId()) && drop.test(affected.subId())) {
                dropped.add(affected);
            }
        }
        return dropped;
    }

    /**
     * Which of {@code liveSubIds} were scoped by a claim in {@code changed}.
     *
     * <p>The caller supplies the live ids and their table refs, because this map must not be the
     * thing that decides a subscription exists — see the lock rule above. A sub with no entry
     * contributes nothing, which is the common case and is why this is cheap.
     *
     * @param changed     the claims whose value moved or was withdrawn
     * @param liveSubIds  every subscription currently installed
     * @param tableRefOf  the table a sub id is bound to, for the reject frame
     */
    List<DroppedSub> movedBy(final Set<String> changed, final List<Integer> liveSubIds,
            final IntFunction<String> tableRefOf) {
        if (changed.isEmpty()) {
            return List.of();
        }
        final List<DroppedSub> affected = new ArrayList<>();
        for (final int subId : liveSubIds) {
            final Set<String> injected = bySub.get(subId);
            if (injected == null) {
                continue;   // no principal params: nothing a claim change can invalidate
            }
            for (final String claim : injected) {
                if (changed.contains(claim)) {
                    final String tableRef = tableRefOf.apply(subId);
                    affected.add(new DroppedSub(subId, tableRef == null ? "" : tableRef));
                    break;
                }
            }
        }
        return affected;
    }
}
