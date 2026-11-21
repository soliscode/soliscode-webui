/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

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
        return sweep(() -> List.copyOf(refs.keySet()));
    }

    private SubscriptionSweep sweep(final Supplier<List<Integer>> subIds) {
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
                subIds);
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

        final SubscriptionSweep.Dropped out = sweep().run();

        assertEquals(List.of(7), dropped, "the re-point must drop it");
        assertEquals(1, out.forbidden().size(), "and it is a DENIAL: audited, UNAUTHORIZED");
        assertEquals("derived", out.forbidden().get(0).tableRef());
        assertEquals(Set.of(), out.decidedUnder(), "carrying the roles the decision used");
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

        assertEquals(1, sweep().run().forbidden().size(),
                "the committed floor still refuses — an incomplete view may never permit");
    }

    /** ...and the floor is a BLIP, not a denial: entitled roles keep it, and a re-subscribe resets it. */
    @Test
    void theFloorAdmitsASessionThatHoldsTheRole() {
        refs.put(7, "derived");
        committed.put(7, reading("prices"));
        current.put("derived", reading("prices"));
        roles = Set.of("admin");

        final SubscriptionSweep.Dropped out = sweep().run();

        assertTrue(dropped.isEmpty(), "entitled on both halves: nothing is dropped");
        assertTrue(out.forbidden().isEmpty());
        assertEquals(Set.of("admin"), out.decidedUnder(),
                "and the roles travel with the result, for the audit the emitter writes later");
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

        assertEquals(1, sweep.run().forbidden().size(), "the first sweep removed it");
        assertTrue(sweep.run().forbidden().isEmpty(),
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
        assertEquals(1, sweep().run().forbidden().size(), "the floor drops the LIVE subscription");

        dropped.clear();
        removed.clear();
        committed.remove(7);   // what a re-subscribe leaves behind: no floor, only what it reads now
        assertTrue(sweep().run().forbidden().isEmpty(),
                "...and the re-subscribe is admitted, so the floor was a blip and not a denial");
    }

    /**
     * A sub id with no binding is dropped, fail closed. {@code run()} documents this as unreachable from a
     * caller holding the lifecycle lock; the guard is still the only thing between a null ref and the
     * gate, and NullAway does not check it (#336: it does not see the {@code @Nullable} in
     * {@code IntFunction<@Nullable String>}, even in JSpecify mode as of 0.14.3), so this test does.
     */
    @Test
    void aSubIdWithNoBindingIsDroppedWithAnEmptyRef() {
        refs.put(8, "open");
        final SubscriptionSweep.Dropped out = sweep(() -> List.of(8, 9)).run();

        assertEquals(List.of(9), dropped, "the open sub stays; the unbound one is dropped");
        assertEquals(1, out.forbidden().size(), "and only it is reported");
        assertEquals("", out.forbidden().get(0).tableRef(), "reported under an empty ref, not null");
    }

    /** A physical table reads nothing, so a sweep over it asks only its own gate. */
    @Test
    void aPhysicalSubscriptionIsJudgedByItsOwnGateAlone() {
        refs.put(7, "prices");
        // No committed contract and no current one: `canKeep` sees two empty input sets.
        assertEquals(1, sweep().run().forbidden().size(), "`prices` requires `admin`");

        dropped.clear();
        removed.clear();
        refs.clear();
        refs.put(8, "open");
        assertTrue(sweep().run().forbidden().isEmpty(), "...and `open` requires nothing");
    }
}
