package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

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
        IntFunction<VirtualScopeContract.Table> committed, IntFunction<String> tableRefs,
        IntPredicate drop, Supplier<List<Integer>> subIds) {

    /**
     * What one sweep removed, split by what can HONESTLY be said about it.
     *
     * @param forbidden     the table is known and this session may not read it: a DENIAL, so the caller
     *                      owes UNAUTHORIZED and the doc-10 {@code subscription.revoked} audit event
     * @param indeterminate dropped because its binding could not be read at all, which is a different
     *                      claim: STALE and no audit
     */
    record Dropped(List<DroppedSub> forbidden, List<DroppedSub> indeterminate) {
    }

    /**
     * Drop every subscription this session may no longer read.
     *
     * <p>Two outcomes, because two different things can be wrong. A known, forbidden table is a denial.
     * A sub with NO remembered binding is not known to be forbidden — it is mid-install ({@code views.put}
     * precedes {@code subTableRefs.put}) or mid-move (a re-SUBSCRIBE clears the binding before building
     * the new view) — and a thread that cannot identify a subscription cannot authorize it. It is dropped,
     * because an incomplete view may never PERMIT, but reported as indeterminate: {@code revoked} in a
     * security audit log must not come to mean "raced a republish".
     *
     * <p>REF first, contract second, in that order, because the subscribe commits them the other way
     * round ({@code subScopeContracts} then {@code subTableRefs}, both under one {@code subsLock}): having
     * observed the later write we must observe the earlier, so a visible ref never carries a floor that is
     * merely not-yet-written. A null floor means "no inputs" — true for a physical table — not "unknown".
     *
     * @param failClosedOnUnknown true on the session's OWN socket thread, where a subscribe cannot be in
     *                            flight and a missing binding really is "should not happen"; false for the
     *                            pooled activation sweep, which can observe either window above
     */
    Dropped run(final boolean failClosedOnUnknown) {
        final List<DroppedSub> forbidden = new ArrayList<>();
        final List<DroppedSub> indeterminate = new ArrayList<>();
        final Set<String> held = roles.get();
        for (final int subId : subIds.get()) {
            final String tableRef = tableRefs.apply(subId);
            final boolean unknown = tableRef == null;
            if ((!unknown && authorizer.canKeep(held, tableRef, current.apply(tableRef),
                    committed.apply(subId))) || !drop.test(subId)) {
                continue;   // entitled, or something removed it first: one drop, one reject, one audit
            }
            (unknown && !failClosedOnUnknown ? indeterminate : forbidden)
                    .add(new DroppedSub(subId, unknown ? "" : tableRef));
        }
        return new Dropped(forbidden, indeterminate);
    }
}
