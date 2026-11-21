/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.monolith.MarketDataBackend.TableHandle;
import com.soliscode.webui.plugin.host.ingest.LastValueCache;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.ViewInstance;
import com.soliscode.webui.view.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A released scope's rows must not survive in the UI server's store, nor seed a re-subscribe (#242).
 *
 * <p><strong>Written as the reproduction, before the design.</strong> #242 was filed from a reading of
 * the code rather than a measurement, because the previous reading of this area was wrong — #241's
 * first rule rested on "nothing live can hold a row the host cache dropped", which is the claim this
 * file settles. The red case below is what the fix had to turn green.
 *
 * <p>It drives the REAL classes on both sides of the gap: {@link LastValueCache} (the host's store) and
 * {@link MaterializedTable} (the UI server's). It does not go through the websocket or
 * {@code ResumableSession}, deliberately — {@code SwpScopedSubscriptionTest}'s javadoc records that an
 * earlier row-level assertion through that harness "proved the harness rather than the feature". The
 * seam each step models is named in the comments so a reader can check the model against the code.
 */
final class ReleasedScopeStaleRowTest {

    private static final String TABLE = "files";
    private static final String DIR = "dir";
    private static final List<String> PARAM_COLUMNS = List.of(DIR);

    private static FieldMap scope(final String dir) {
        return FieldMap.builder().string(DIR, dir).build();
    }

    /** What a scoped subscription's view filter does: admit only this scope's rows (ScopePredicate). */
    private static RowFilter scopedTo(final String dir) {
        return (key, row) -> dir.equals(row.getString(DIR));
    }

    private static RecordDelta.Upsert row(final String dir, final String name) {
        return new RecordDelta.Upsert(RecordKey.of(dir + "/" + name),
                FieldMap.builder().string(DIR, dir).string("name", name).build());
    }

    /** Counts the rows a freshly created view is SEEDED with — what a re-subscribing client sees. */
    private static long seededRows(final MaterializedTable table, final String dir) {
        final ViewInstance view = table.createView(scopedTo(dir), List.of(SortKey.asc("name")),
                Viewport.of(0, 100), delta -> { });
        try {
            return view.membershipSize();
        } finally {
            view.close();
        }
    }

    /**
     * The host's eviction publishes NOTHING — the fact the whole defect rests on.
     *
     * <p>{@code LastValueCache.evictScope}'s javadoc says so ("a local eviction, not a deletion:
     * nothing is published, because the source never said those rows ceased to exist"), and
     * {@code ScopedDemandTest} asserts the host's rows are gone — but nothing asserted the SILENCE,
     * which is the half that leaves the other store stranded. Asserted structurally rather than in
     * prose: the method takes no sink, so it could not emit a delete even if it wanted to.
     */
    @Test
    void theHostsEvictionIsSilent() throws Exception {
        final LastValueCache host = new LastValueCache();
        host.apply(row("/home", "a"));
        host.apply(row("/etc", "b"));

        assertEquals(1, host.evictScope(scope("/etc"), List.of()),
                "the released scope's row leaves the host's store");
        assertEquals(1, host.size());
        assertEquals(2, LastValueCache.class.getMethod("evictScope", FieldMap.class, Collection.class)
                        .getParameterCount(),
                "evictScope takes a scope and the retained set — and no publisher, which is why the UI "
                        + "server's store cannot learn about a release through the delta stream");
    }

    /**
     * THE DEFECT, and the case that was red until #242: a re-subscribe must not be seeded from a
     * released scope's rows.
     *
     * <p>The sequence, and where each step lives:
     *
     * <ol>
     *   <li>both scopes demanded, so the bus carries their rows into the UI server's table
     *       ({@code SourceTableFeed} → {@code MaterializedTable.apply});</li>
     *   <li>{@code /etc} is released. The host evicts and publishes nothing, so the UI store is told
     *       by the one carrier that can tell it — {@code DemandCoordinator} handing over the new
     *       demand set, which is what {@code scopeDemand} models here;</li>
     *   <li>a client subscribes to {@code /etc} again: {@code ResumableSession} calls
     *       {@code createView(...)}, seeded from the store, and only THEN publishes demand.</li>
     *   </ol>
     *
     * <p>Before the fix the store still held {@code /etc}'s row and the view was seeded with it, and no
     * later delta would ever retract it — the source does not know the UI server is holding it.
     */
    @Test
    void aReSubscribeMustNotBeSeededWithAReleasedScopesRows() {
        final MaterializedTable ui = new MaterializedTable(TABLE);
        ui.scopeDemand(PARAM_COLUMNS, Set.of(scope("/home"), scope("/etc")));
        ui.apply(row("/home", "a"));
        ui.apply(row("/etc", "b"));
        assertEquals(2, ui.size(), "both demanded scopes' rows reach the UI server's store");

        ui.scopeDemand(PARAM_COLUMNS, Set.of(scope("/home")));   // /etc released

        assertEquals(0, seededRows(ui, "/etc"),
                "a client re-subscribing to a released scope must not be seeded from rows the host no "
                        + "longer holds: the source refreshes the ones that still exist and never "
                        + "retracts the ones that do not");
        assertEquals(1, ui.size(), "and the row is gone from the store, not merely hidden from a view");
    }

    /**
     * The FENCE: a late row for a released scope is not admitted (#242 round 1's Blocker).
     *
     * <p>Not hypothetical, and the reason the fence and the eviction are one call. A release is not
     * published to the host immediately — {@code DemandCoordinator.LINGER} is 150ms — and the host's
     * stream stays open until it reconciles after that. So the source keeps sending the released
     * scope's rows for a window wide enough to lose to reliably, and an eviction alone would be
     * re-filled by them.
     */
    @Test
    void aLateRowForAReleasedScopeIsNotAdmitted() {
        final MaterializedTable ui = new MaterializedTable(TABLE);
        ui.scopeDemand(PARAM_COLUMNS, Set.of(scope("/home"), scope("/etc")));
        ui.apply(row("/etc", "b"));

        ui.scopeDemand(PARAM_COLUMNS, Set.of(scope("/home")));
        ui.apply(row("/etc", "late"));   // the stream has not closed yet

        assertEquals(0, seededRows(ui, "/etc"),
                "a row arriving after its scope was released must not be admitted: the eviction would "
                        + "otherwise be undone by the tail of a stream the host has not yet closed");
    }

    /**
     * An OVERLAPPING retained scope keeps its rows — the guard the design gate asked for.
     *
     * <p>Round 1's version of this used disjoint {@code /home} vs {@code /etc}, which the gate
     * correctly called the wrong guard: eviction consults what is RETAINED precisely because a scope is
     * a {@link FieldMap} and {@code {dir}} is a subset of {@code {dir, depth}}. Releasing the broader
     * scope must spare the narrower one's rows, which is why {@code LastValueCache.evictScope} "asks
     * what is still held instead of arguing about shapes" — and why this store must too.
     */
    @Test
    void anOverlappingRetainedScopeKeepsItsRows() {
        final MaterializedTable ui = new MaterializedTable(TABLE);
        final FieldMap broad = FieldMap.builder().string(DIR, "/home").build();
        final FieldMap narrow = FieldMap.builder().string(DIR, "/home").int64("depth", 2L).build();
        ui.scopeDemand(List.of(DIR), Set.of(broad, narrow));
        ui.apply(new RecordDelta.Upsert(RecordKey.of("k1"), FieldMap.builder()
                .string(DIR, "/home").int64("depth", 2L).string("name", "a").build()));

        ui.scopeDemand(List.of(DIR), Set.of(narrow));   // the BROADER scope is released

        assertEquals(1, ui.size(),
                "the row is a member of the still-demanded narrower scope, so releasing the broader "
                        + "one must not take it");
    }

    /** Decimal scope values differ in SCALE between a row and a scope, so the comparison must canonicalise. */
    @Test
    void aDecimalScopeIsMatchedAcrossScale() {
        final MaterializedTable ui = new MaterializedTable("ticks");
        final FieldMap asked = FieldMap.builder().decimal("tick", new BigDecimal("0.50")).build();
        ui.scopeDemand(List.of("tick"), Set.of(asked));
        ui.apply(new RecordDelta.Upsert(RecordKey.of("k1"), FieldMap.builder()
                .decimal("tick", new BigDecimal("0.5")).string("name", "a").build()));

        assertEquals(1, ui.size(),
                "0.5 and 0.50 are one scope (#186), so the row must be admitted — comparing with "
                        + "equals would make every decimal-scoped row look undemanded and empty the table");
    }

    /**
     * A TAP sees the eviction, not just a view.
     *
     * <p>A virtual table consumes this store through {@code tap()} rather than a view
     * ({@code VirtualTableService}), so a view-only notification would leave a derived table deriving
     * from rows the store no longer has — the same defect one layer up, which is the whole shape of
     * #242.
     */
    @Test
    void aTapSeesTheEvictionAsADelete() throws Exception {
        final MaterializedTable ui = new MaterializedTable(TABLE);
        ui.scopeDemand(PARAM_COLUMNS, Set.of(scope("/home"), scope("/etc")));
        ui.apply(row("/etc", "b"));
        final List<RecordDelta> seen = new ArrayList<>();
        try (AutoCloseable tap = ui.tap(delta -> seen.add(delta))) {
            ui.scopeDemand(PARAM_COLUMNS, Set.of(scope("/home")));

            // The tap is SEEDED with a snapshot of the resident rows when it attaches (documented on
            // `tap`), so the upsert comes first and the assertion is on the LAST delta — asserting the
            // whole list would be asserting the seeding, not the eviction.
            assertEquals(new RecordDelta.Delete(RecordKey.of("/etc/b")), seen.get(seen.size() - 1),
                    "an eviction must reach a tap as a removal, or a virtual table keeps deriving from "
                            + "a row that is gone");
        }
    }

    /**
     * An UNATTRIBUTABLE row is REFUSED at the door and never evicted once inside.
     *
     * <p>A row carrying no param column belongs to no scope, so "in no demanded scope" is true of it.
     * The two directions then want opposite things, and both are the fail-closed one for their own
     * side: deleting such a row destroys data nobody can attribute ({@code evictScope} calls that "the
     * worse of the two failures"), while admitting one creates a row no scope can own.
     *
     * <p><strong>An earlier version of this case asserted that the door ADMITS it, on the grounds that
     * the row is inert either way — "no scoped view can match it, since a scope filter tests the very
     * column it lacks". That premise is false, and this MR's review found it.</strong> A scope filter
     * tests only the columns the SCOPE names, so a subscription scoped by a SUBSET of the params
     * matches a row missing the rest: with params {@code [dir, name]}, a {@code {dir:/home}}
     * subscription receives a row that has {@code dir} and no {@code name}. The subset relation is the
     * same one that made "a row belongs to one scope" false in #239, one step further on.
     *
     * <p>So the door is strict, which also makes this store agree with the host —
     * {@code SourceIngestBridge.unattributable} is {@code missingParam || outOfScope} — rather than
     * being the lenient end of a divergence, which is #210's shape.
     */
    @Test
    void anUnattributableRowIsRefusedAtTheDoorAndSparedByTheEviction() {
        final MaterializedTable ui = new MaterializedTable(TABLE);
        ui.scopeDemand(PARAM_COLUMNS, Set.of(scope("/home")));

        ui.apply(new RecordDelta.Upsert(RecordKey.of("orphan"),
                FieldMap.builder().string("name", "x").build()));

        assertEquals(0, ui.size(),
                "refused: it belongs to no scope, and a subset-scoped subscription would receive it");

        // The other half, which is NOT the negation of the first: a row that got in while the table
        // was unscoped is spared when the fence is armed over it.
        final MaterializedTable held = new MaterializedTable(TABLE);
        held.apply(new RecordDelta.Upsert(RecordKey.of("orphan"),
                FieldMap.builder().string("name", "x").build()));
        assertEquals(1, held.size(), "premise: unscoped, so nothing judged it");

        held.scopeDemand(PARAM_COLUMNS, Set.of());   // nothing demanded at all

        assertEquals(1, held.size(),
                "and the eviction spares it: deleting data nobody can attribute is unrecoverable");
    }

    /** An UNSCOPED table is untouched: no param columns means no fence and no eviction. */
    @Test
    void anUnscopedTableIsUnaffected() {
        final MaterializedTable ui = new MaterializedTable("notes");
        ui.scopeDemand(List.of(), Set.of());
        ui.apply(new RecordDelta.Upsert(RecordKey.of("k1"),
                FieldMap.builder().string("name", "a").build()));

        assertEquals(1, ui.size(),
                "an unscoped table has one scope, 'all of it' — there is nothing to admit against");
    }

    /**
     * THE COMPOSITION, which until round 8 of this MR's review nothing exercised: a scope released at
     * the coordinator leaves the store that holds its rows.
     *
     * <p>Every other case in this file drives {@code MaterializedTable.scopeDemand} by hand, which
     * tests the primitive and says nothing about whether anything calls it. The review mutated the
     * production wiring — {@code new DemandCoordinator(demandPublisher, storeHandover(tables))} back to
     * the handover-less constructor — and <strong>all 603 tests in this module stayed green</strong>,
     * because every other test either injects its own consumer or takes the no-op default. The one line
     * this MR exists for was pinned by nothing.
     *
     * <p>So this builds the handover with {@code MarketDataBackend.storeHandover}, exactly as
     * {@code start()} does, and drives it through a real {@code DemandCoordinator}: subscribe a scope,
     * see its rows admitted, release it, and require both that the rows are gone and that a
     * re-subscribing view is seeded with nothing. What remains unpinned is {@code start()}'s single call
     * to {@code storeHandover}; only a boot-level assertion would cover that.
     */
    @Test
    void aScopeReleasedAtTheCoordinatorLeavesTheStoreThatHoldsItsRows() {
        final MaterializedTable ui = new MaterializedTable(TABLE);
        final Map<String, TableHandle> served = Map.of(TABLE, new TableHandle(ui, List.of(),
                List.of(new ScopeParam(DIR, DIR, "string", true, "client", List.of(), null, null))));
        final DemandPublisher publisher = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                throw new AssertionError("the coordinator publishes SCOPES, never bare ids");
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
            }

            @Override
            public void close() {
            }
        };

        try (DemandCoordinator coordinator = new DemandCoordinator(publisher,
                MarketDataBackend.storeHandover(served), inlineScheduler())) {
            coordinator.metadataDemand(Set.of(), Set.of(TABLE));
            coordinator.sessionScopes("s1", Set.of(new TableScope(TABLE, scope("/home"))));

            ui.apply(row("/home", "a"));
            assertEquals(1, ui.size(), "premise: the demanded scope's rows are admitted");

            coordinator.sessionScopes("s1", Set.of());   // the client goes away

            assertEquals(0, ui.size(),
                    "the released scope's rows must leave the UI store — nothing else evicts them, "
                            + "which is the whole of #242");
            assertEquals(0, seededRows(ui, "/home"),
                    "...and a re-subscribing view is seeded with nothing, which is how the defect was "
                            + "observed: a stale seed before demand reopens");
        }
    }

    /** Runs a lingered publish INLINE, so the assertions are on the handover rather than on a timer. */
    private static ScheduledThreadPoolExecutor inlineScheduler() {
        return new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable command, final long delay,
                    final TimeUnit unit) {
                command.run();
                return super.schedule(() -> { }, 0, unit);
            }
        };
    }
}
