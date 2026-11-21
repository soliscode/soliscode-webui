/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

/**
 * WHICH of a session's live subscriptions must be dropped, asked of the gate as it stands right now
 * (doc 09 §Authorization, #233). How the drop is reported is {@link SubscriptionRejects}; the lock,
 * the bound check and the emission stay with the session, which owns its own lifecycle.
 *
 * <p>Extracted because {@code ResumableSession} is at the 2000-line checkstyle cap, and the split it
 * forced is the right one: this type answers a question about ENTITLEMENT from four values it is
 * handed, and holds no session state, which is also what makes it testable without a socket.
 *
 * @param roles     read LIVE, because a sweep can run on the activation pool while the socket thread
 *                  swaps the role set
 * @param current   what a table reads NOW, from the active contract
 * @param committed what a subscription's table read when it was admitted, or null when it remembered
 *                  none
 * @param tableRefs what a sub id is bound to, or null while a subscribe is installing or moving it
 * @param drop      removes a subscription and reports whether THIS call removed a live one — the only
 *                  honest basis for auditing and rejecting a drop once two threads can perform one
 * @param subIds    the live sub ids to consider, snapshotted by the caller
 */
record SubscriptionSweep(ResourceAuthorizer authorizer, Supplier<Set<String>> roles,
        Function<String, VirtualScopeContract.Table> current,
        IntFunction<VirtualScopeContract.@Nullable Table> committed, IntFunction<@Nullable String> tableRefs,
        IntPredicate drop, Supplier<List<Integer>> subIds) {

    /**
     * What one sweep removed, and the roles it DECIDED under.
     *
     * <p>The roles travel with the result because the emitter records them in the
     * {@code subscription.revoked} audit event, and it runs after the lock is released: a TOKEN_REFRESH
     * landing in between would otherwise have the audit name roles that were not the roles the denial was
     * computed from — possibly ones that would now pass.
     */
    record Dropped(List<DroppedSub> forbidden, Set<String> decidedUnder) {
    }

    /**
     * Drop every subscription this session may no longer read.
     *
     * <p>A sub with no remembered binding is dropped too — fail closed, this is security code — and that
     * is UNREACHABLE rather than merely unlikely, which is worth stating because an earlier draft built a
     * second reporting path for it. The windows in which a sub sits in {@code views} with no binding are
     * real (install writes {@code views} before {@code subTableRefs}; a re-SUBSCRIBE clears the binding
     * before building the new view) but they are all inside {@code onSubscribe}, which every socket-thread
     * dispatch runs under {@code lifecycleLock} via {@code runIfCurrent} — and every caller of this sweep
     * holds that same lock. So no caller can observe one, and if that ever stops being true, the behaviour
     * this leaves is the conservative one.
     *
     * <p>REF first, contract second, in that order, because the subscribe commits them the other way
     * round ({@code subScopeContracts} then {@code subTableRefs}, both under one {@code subsLock}): having
     * observed the later write we must observe the earlier, so a visible ref never carries a floor that is
     * merely not-yet-written. A null floor means "no inputs" — true for a physical table — not "unknown".
     */
    Dropped run() {
        final List<DroppedSub> dropped = new ArrayList<>();
        final Set<String> held = roles.get();
        for (final int subId : subIds.get()) {
            final @Nullable String tableRef = tableRefs.apply(subId);
            if (tableRef != null && authorizer.canKeep(held, tableRef, current.apply(tableRef),
                    committed.apply(subId))) {
                continue;   // entitled
            }
            if (drop.test(subId)) {
                dropped.add(new DroppedSub(subId, tableRef == null ? "" : tableRef));
            }
            // else something removed it first — one drop, one reject, one audit
        }
        return new Dropped(dropped, held);
    }
}
