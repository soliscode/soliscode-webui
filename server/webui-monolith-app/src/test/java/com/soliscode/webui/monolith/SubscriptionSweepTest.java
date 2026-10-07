package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import com.soliscode.webui.metadata.AppDefinition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which live subscriptions a re-authorization drops, and what it is willing to SAY about each (#233).
 *
 * <p>Unit, not integration, because the question is about four values: the roles, what the table reads
 * now, what it read when the subscription was admitted, and whether its binding can be read at all. The
 * interleavings that produce the last of those cannot be placed by a test — they are an activation
 * landing inside a subscribe — so what is pinned here is the DECISION for each state, which is the half
 * that can be.
 */
final class SubscriptionSweepTest {

    /** `prices` is gated on `admin`; `open` is not. */
    private static final String DOC = """
            { "app": { "id": "a", "version": "1" },
              "tables": [ { "id": "prices", "requiredRoles": ["admin"] }, { "id": "open" } ] }
            """;

    private final Map<Integer, String> refs = new LinkedHashMap<>();
    private final Map<Integer, VirtualScopeContract.Table> committed = new LinkedHashMap<>();
    private final Map<String, VirtualScopeContract.Table> current = new LinkedHashMap<>();
    private final List<Integer> dropped = new ArrayList<>();
    private final Set<Integer> removed = new LinkedHashSet<>();
    private Set<String> roles = Set.of();

    private static VirtualScopeContract.Table reading(final String... inputs) {
        return new VirtualScopeContract.Table(List.of(), Set.of(), Set.of(), Set.of(inputs));
    }

    private SubscriptionSweep sweep() {
        final ResourceAuthorizer authz = new ResourceAuthorizer(new MockEnvironment(), null);
        authz.onActivated(new AppDefinition("a", "1", "e1", DOC));
        return new SubscriptionSweep(authz, () -> roles,
                ref -> current.getOrDefault(ref, reading()), committed::get, refs::get,
                subId -> {
                    // A real `dropSub` reports whether THIS call removed a live view, so a second call for
                    // the same sub id answers false and nothing may be said about it twice.
                    dropped.add(subId);
                    return removed.add(subId);
                },
                () -> List.copyOf(refs.keySet()));
    }

    /**
     * The half #233 is about: the table now reads a source this session may not read.
     *
     * <p>`derived` declares no roles of its own and its committed contract read nothing gated, so every
     * check that looks only at what it agreed to passes it. Only the CURRENT contract refuses.
     */
    @Test
    void aSubscriptionIsDroppedWhenItsTableNOWReadsSomethingForbidden() {
        refs.put(7, "derived");
        committed.put(7, reading("open"));
        current.put("derived", reading("prices"));   // re-pointed by a republish

        final SubscriptionSweep.Dropped out = sweep().run(true);

        assertEquals(List.of(7), dropped, "the re-point must drop it");
        assertEquals(1, out.forbidden().size(), "and it is a DENIAL: audited, UNAUTHORIZED");
        assertEquals("derived", out.forbidden().get(0).tableRef());
        assertTrue(out.indeterminate().isEmpty());
    }

    /**
     * The half that needs no ordering argument: the COMMITTED set is a floor.
     *
     * <p>This is the un-served case. A republish that drops `derived` from the document leaves
     * {@code of()} answering with the empty contract, so "now" checks nothing — and the empty-schema
     * fence that will tear this subscription down is enqueued on a pool, so it has not necessarily run.
     * An emptier view may not PERMIT, so the floor still refuses.
     */
    @Test
    void anEmPTIERCurrentViewCannotPermitWhatTheCommittedOneForbade() {
        refs.put(7, "derived");
        committed.put(7, reading("prices"));   // admitted when it read the gated source
        // `current` has no entry: un-served, so the contract is empty and "now" alone would allow it.

        assertEquals(1, sweep().run(true).forbidden().size(),
                "the committed floor still refuses — an incomplete view may never permit");
    }

    /** ...and the floor is a BLIP, not a denial: entitled roles keep it, and a re-subscribe resets it. */
    @Test
    void theFloorAdmitsASessionThatHoldsTheRole() {
        refs.put(7, "derived");
        committed.put(7, reading("prices"));
        current.put("derived", reading("prices"));
        roles = Set.of("admin");

        final SubscriptionSweep.Dropped out = sweep().run(true);

        assertTrue(dropped.isEmpty(), "entitled on both halves: nothing is dropped");
        assertTrue(out.forbidden().isEmpty() && out.indeterminate().isEmpty());
    }

    /**
     * An unreadable binding: the SAME state, two different things worth saying about it.
     *
     * <p>On the session's own socket thread a subscribe cannot be in flight, so a missing binding is
     * "should not happen" and fails closed as a denial. On the activation pool it is ordinary — the sub is
     * mid-install or mid-move — and calling that a revocation would make {@code subscription.revoked} mean
     * "raced a republish". Dropped either way, because an incomplete view may never permit.
     */
    @Test
    void anUnreadableBindingIsADenialOnItsOwnThreadAndMerelySTALEOnThePool() {
        refs.put(7, null);   // in `views`, binding not readable
        final SubscriptionSweep.Dropped ownThread = sweep().run(true);
        assertEquals(1, ownThread.forbidden().size(), "fail closed on the session's own thread");
        assertTrue(ownThread.indeterminate().isEmpty());

        dropped.clear();
        removed.clear();
        final SubscriptionSweep.Dropped pooled = sweep().run(false);
        assertEquals(1, pooled.indeterminate().size(), "...but the pool cannot call this a revocation");
        assertTrue(pooled.forbidden().isEmpty());
        assertEquals("", pooled.indeterminate().get(0).tableRef(),
                "and it does not name a table it could not read");
    }

    /**
     * Two sweeps, ONE drop reported — because two triggers fire per activation and a `DroppedSub` is an
     * audit record plus a terminal reject.
     */
    @Test
    void aSubscriptionAlreadyRemovedIsNotAuditedOrRejectedTwice() {
        refs.put(7, "derived");
        current.put("derived", reading("prices"));
        final SubscriptionSweep sweep = sweep();

        assertEquals(1, sweep.run(false).forbidden().size(), "the first sweep removed it");
        assertTrue(sweep.run(false).forbidden().isEmpty(),
                "the second removed nothing, so it has nothing to report");
    }

    /**
     * The floor is a BLIP, not a denial: a RE-SUBSCRIBE is judged by the current contract alone.
     *
     * <p>The cost the monotonic rule accepts is that a subscription admitted when its table read a gated
     * source is dropped after a role shrink even if the table has since been re-pointed at something it
     * may read. That has to be recoverable, or it is not a blip — and it is, because the floor lives in
     * the subscription's committed contract, which a re-subscribe overwrites (or removes). Here the same
     * session, same roles, asks about the same table with NO committed contract: admitted.
     */
    @Test
    void aReSubscribeIsJudgedByTheCurrentContractAlone() {
        refs.put(7, "derived");
        committed.put(7, reading("prices"));   // admitted when it read the gated source
        current.put("derived", reading("open"));   // since re-pointed at an open one
        assertEquals(1, sweep().run(true).forbidden().size(), "the floor drops the LIVE subscription");

        dropped.clear();
        removed.clear();
        committed.remove(7);   // what a re-subscribe leaves behind: no floor, only what it reads now
        assertTrue(sweep().run(true).forbidden().isEmpty(),
                "...and the re-subscribe is admitted, so the floor was a blip and not a denial");
    }

    /** A physical table reads nothing, so a sweep over it asks only its own gate. */
    @Test
    void aPhysicalSubscriptionIsJudgedByItsOwnGateAlone() {
        refs.put(7, "prices");
        // No committed contract and no current one: `canKeep` sees two empty input sets.
        assertEquals(1, sweep().run(true).forbidden().size(), "`prices` requires `admin`");

        dropped.clear();
        removed.clear();
        refs.clear();
        refs.put(8, "open");
        assertTrue(sweep().run(true).forbidden().isEmpty(), "...and `open` requires nothing");
    }
}
