/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

import com.soliscode.webui.common.field.FieldType;

/**
 * Which subscriptions a change OUTSIDE them has made stale, and which it drops.
 *
 * <p>Sibling of {@link InjectedClaims}, and extracted for the same reason (#197):
 * {@code ResumableSession} is at the 2000-line checkstyle cap, and this decision needs no session —
 * it takes the live ids and their captured schemas and answers which ones no longer match. The cap
 * is right about it, as it was about {@link SubscriptionSweep} and {@link SubscriptionRejects}.
 *
 * <p>STALE is not a denial: the server has torn the stream down and the client should re-subscribe.
 * Both passes that produce it live here or in {@link InjectedClaims}; the authorization denial lives
 * in {@link SubscriptionSweep}, and keeping them apart is what stops a structural drop being audited
 * as a revocation.
 */
final class StaleDrops {

    private StaleDrops() {
    }

    /**
     * Subscriptions on {@code tableRef} whose CAPTURED schema differs from {@code newSchema} (#45).
     *
     * <p>Differs by value OR column ORDER — the same order-sensitive criterion
     * {@code VirtualTableService} uses to decide a fresh output table, because a pure reorder IS a
     * schema change. An order-insensitive {@code Map.equals} would miss a reorder and strand those
     * subscriptions on the detached old table.
     *
     * <p>A subscription that re-subscribed AFTER the swap already carries the new schema and is left
     * alone, which is what makes this race-safe with a concurrent SUBSCRIBE.
     *
     * @param liveSubIds every subscription currently installed — supplied, never discovered here
     * @param tableRefOf the table a sub id is bound to
     * @param schemaOf   the schema a sub id captured when it subscribed
     * @param drop       deregisters one subscription. A CONSUMER, not a predicate: the pre-#197
     *                   code ignored {@code dropSub}'s "was it live" answer here and reported the
     *                   drop either way, so consuming the result would be a behaviour change
     *                   smuggled into an extraction
     */
    static List<DroppedSub> schemaChanged(final String tableRef,
            final Map<String, FieldType> newSchema, final List<Integer> liveSubIds,
            final IntFunction<String> tableRefOf,
            final IntFunction<Map<String, FieldType>> schemaOf, final IntConsumer drop) {
        final List<DroppedSub> dropped = new ArrayList<>();
        for (final int subId : liveSubIds) {
            if (tableRef.equals(tableRefOf.apply(subId))
                    && !sameSchema(schemaOf.apply(subId), newSchema)) {
                drop.accept(subId);
                dropped.add(new DroppedSub(subId, tableRef));
            }
        }
        return dropped;
    }

    private static boolean sameSchema(final Map<String, FieldType> a,
            final Map<String, FieldType> b) {
        return a.equals(b) && List.copyOf(a.keySet()).equals(List.copyOf(b.keySet()));
    }
}
