/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scope fence and the scoped eviction, at the store that owns them (#242).
 *
 * <p>{@code ReleasedScopeStaleRowTest} in the monolith is the COMPOSITION — the host evicting silently
 * while this store keeps the rows — and is the reproduction the fix had to turn green. These are the
 * primitive's own cases, which belong beside the primitive: this module's branch gate is 0.90 and
 * JaCoCo sees only the tests that ran in it, so a unit tested one module away is a unit untested here.
 */
final class MaterializedTableScopeTest {

    private static final String DIR = "dir";
    private static final List<String> PARAMS = List.of(DIR);

    private static FieldMap scope(final String dir) {
        return FieldMap.builder().string(DIR, dir).build();
    }

    private static RecordDelta.Upsert row(final String key, final String dir) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string(DIR, dir).string("n", key).build());
    }

    /** A row carrying no param column at all, so no scope can own it. */
    private static RecordDelta.Upsert orphan(final String key) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("n", key).build());
    }

    private static MaterializedTable scoped(final String... demanded) {
        final MaterializedTable table = new MaterializedTable("files");
        final Set<FieldMap> scopes = new java.util.LinkedHashSet<>();
        for (final String dir : demanded) {
            scopes.add(scope(dir));
        }
        table.scopeDemand(PARAMS, scopes);
        return table;
    }

    @Test
    void anUpsertForADemandedScopeIsAdmitted() {
        final MaterializedTable table = scoped("/home");
        table.apply(row("a", "/home"));
        assertEquals(1, table.size());
    }

    @Test
    void anUpsertForAnUndemandedScopeIsRefused() {
        final MaterializedTable table = scoped("/home");
        table.apply(row("b", "/etc"));
        assertEquals(0, table.size(), "nothing demands /etc, so its rows must not enter the store");
    }

    /**
     * A PATCH onto a held row is judged by the MERGED row, which is #239 one layer up.
     *
     * <p>A patch carries only what MOVED, so it usually cannot be attributed from its own fields. The
     * guard is inside this class precisely so it can read the held row under the monitor — a fence
     * outside the store could not.
     */
    @Test
    void aPatchOntoAHeldRowIsJudgedByTheMergedRow() {
        final MaterializedTable table = scoped("/home");
        table.apply(row("a", "/home"));

        table.apply(new RecordDelta.Patch(RecordKey.of("a"),
                FieldMap.builder().string("n", "updated").build()));

        assertEquals(1, table.size());
        assertEquals("updated", table.snapshotRows().get(RecordKey.of("a")).getString("n"),
                "a patch omitting its scope column is admitted when the row it lands on is demanded");
    }

    /** An insert-shaped patch carries no held row to inherit from, so it must carry its own scope. */
    @Test
    void anInsertShapedPatchForAnUndemandedScopeIsRefused() {
        final MaterializedTable table = scoped("/home");

        table.apply(new RecordDelta.Patch(RecordKey.of("ghost"),
                FieldMap.builder().string(DIR, "/etc").string("n", "x").build()));

        assertEquals(0, table.size(), "it would INSERT, so it is judged like an upsert");
    }

    /** A patch that would MOVE a held row into an undemanded scope is refused. */
    @Test
    void aPatchMovingARowToAnUndemandedScopeIsRefused() {
        final MaterializedTable table = scoped("/home");
        table.apply(row("a", "/home"));

        table.apply(new RecordDelta.Patch(RecordKey.of("a"), scope("/etc")));

        assertEquals("/home", table.snapshotRows().get(RecordKey.of("a")).getString(DIR),
                "the merged row would belong to /etc, which nothing demands");
    }

    @Test
    void deletesAndClearsAreNeverFenced() {
        final MaterializedTable table = scoped("/home");
        table.apply(row("a", "/home"));

        table.apply(new RecordDelta.Delete(RecordKey.of("a")));
        assertEquals(0, table.size(), "a delete removes rather than adds, so there is nothing to admit");

        table.apply(row("b", "/home"));
        table.apply(new RecordDelta.Clear());
        assertEquals(0, table.size());
    }

    @Test
    void releasingAScopeEvictsItsRowsAndNotifiesAView() {
        final MaterializedTable table = scoped("/home", "/etc");
        table.apply(row("a", "/home"));
        table.apply(row("b", "/etc"));
        final ViewInstance view = table.createView(RowFilter.all(), List.of(SortKey.asc("n")),
                Viewport.of(0, 100), delta -> { });

        table.scopeDemand(PARAMS, Set.of(scope("/home")));

        assertEquals(1, table.size());
        assertEquals(1, view.membershipSize(),
                "a live view must shrink with the store, or it keeps showing a row that is gone");
        view.close();
    }

    @Test
    void anOverlappingRetainedScopeKeepsItsRows() {
        final MaterializedTable table = new MaterializedTable("files");
        final FieldMap broad = scope("/home");
        final FieldMap narrow = FieldMap.builder().string(DIR, "/home").int64("depth", 2L).build();
        table.scopeDemand(PARAMS, Set.of(broad, narrow));
        table.apply(new RecordDelta.Upsert(RecordKey.of("a"), FieldMap.builder()
                .string(DIR, "/home").int64("depth", 2L).string("n", "a").build()));

        table.scopeDemand(PARAMS, Set.of(narrow));

        assertEquals(1, table.size(), "releasing the BROADER scope must spare the narrower one's rows");
    }

    @Test
    void anUnattributableRowIsRefusedAtTheDoorAndKeptOnceInside() {
        final MaterializedTable table = scoped("/home");

        table.apply(orphan("ghost"));

        assertEquals(0, table.size(),
                "a row with no param column belongs to NO scope, so admitting it would let a "
                        + "subset-scoped subscriber receive it; the host drops this shape too");

        // The other direction, which is NOT the negation: one that got in while the table was
        // unscoped survives the fence being armed over it.
        final MaterializedTable held = new MaterializedTable("files");
        held.apply(orphan("ghost"));
        assertEquals(1, held.size(), "premise: unscoped, so nothing judged it");

        held.scopeDemand(PARAMS, Set.of(scope("/home")));

        assertEquals(1, held.size(),
                "and the eviction spares it: deleting data nobody can attribute is the worse failure");
    }

    @Test
    void anUnscopedTableIsNeitherFencedNorEvicted() {
        final MaterializedTable table = new MaterializedTable("notes");
        table.scopeDemand(List.of(), Set.of());
        table.apply(new RecordDelta.Upsert(RecordKey.of("a"),
                FieldMap.builder().string("n", "a").build()));

        table.scopeDemand(List.of(), Set.of());

        assertEquals(1, table.size(), "no param columns means one scope, 'all of it'");
    }

    @Test
    void aDecimalScopeMatchesAcrossScale() {
        final MaterializedTable table = new MaterializedTable("ticks");
        table.scopeDemand(List.of("tick"),
                Set.of(FieldMap.builder().decimal("tick", new BigDecimal("0.50")).build()));

        table.apply(new RecordDelta.Upsert(RecordKey.of("a"), FieldMap.builder()
                .decimal("tick", new BigDecimal("0.5")).string("n", "a").build()));

        assertEquals(1, table.size(), "0.5 and 0.50 are one scope (#186)");
    }

    /**
     * An eviction during a RESEED clears the shadow too, or commit would resurrect the rows.
     *
     * <p>The hazard the design gate required an answer for. During a reseed `apply` mutates only the
     * shadow and notifies nobody; `commit` then installs it wholesale. Evicting only the live rows
     * would let the shadow put every evicted row straight back, with no later delta to correct it —
     * the defect being fixed, arriving through a different door.
     */
    @Test
    void anEvictionDuringAReseedIsNotUndoneByTheCommit() {
        final MaterializedTable table = scoped("/home", "/etc");
        table.apply(row("a", "/home"));

        try (MaterializedTable.ReseedSession reseed = table.beginReseed()) {
            table.apply(row("a", "/home"));
            table.apply(row("b", "/etc"));          // buffered into the shadow

            table.scopeDemand(PARAMS, Set.of(scope("/home")));   // /etc released mid-reseed

            reseed.commit();
        }

        assertEquals(1, table.size(), "the commit must not resurrect the evicted scope's row");
        assertTrue(table.snapshotRows().containsKey(RecordKey.of("a")),
                "while the still-demanded scope's row survives the reseed");
    }

    /** A tap sees an eviction as a removal — a virtual table consumes this store that way. */
    @Test
    void aTapSeesTheEvictionAsADelete() throws Exception {
        final MaterializedTable table = scoped("/home", "/etc");
        table.apply(row("b", "/etc"));
        final List<RecordDelta> seen = new ArrayList<>();
        try (AutoCloseable tap = table.tap(seen::add)) {
            table.scopeDemand(PARAMS, Set.of(scope("/home")));

            assertEquals(new RecordDelta.Delete(RecordKey.of("b")), seen.get(seen.size() - 1),
                    "or a derived table keeps deriving from a row the store no longer has");
        }
    }

    /**
     * A table told it is now UNSCOPED stops fencing and stops evicting (#242, MR review).
     *
     * <p>Not hypothetical: `VirtualTableService` REUSES a virtual output table across a republish when
     * the schema allows, and reuse does not consider whether the params changed. So a table that had
     * params and loses them keeps the same `MaterializedTable` — and if its owner merely SKIPPED the
     * now-unscoped handle instead of telling it, the stale scoped fence would reject every row
     * forever. The owner therefore calls this with empty columns rather than returning early.
     */
    @Test
    void aTableResetToUnscopedStopsFencing() {
        final MaterializedTable table = scoped("/home");
        table.apply(row("a", "/etc"));
        assertEquals(0, table.size(), "fenced while scoped");

        table.scopeDemand(List.of(), Set.of());   // the republish dropped this table's params

        table.apply(row("b", "/etc"));
        assertEquals(1, table.size(),
                "a reused table that lost its params must stop fencing, or it rejects every row for "
                        + "the rest of the activation");
    }


    /**
     * An UPSERT missing a param column is refused, matching the host's {@code missingParam}.
     *
     * <p>Two params here on purpose: with one, "missing a param column" and "carries nothing" are the
     * same case, and the interesting row is the one that MATCHES on the column it does carry.
     */
    @Test
    void anUpsertMissingOneOfTwoParamColumnsIsRefused() {
        final MaterializedTable table = twoParam();

        table.apply(new RecordDelta.Upsert(RecordKey.of("half"),
                FieldMap.builder().string("tenant", "t2").string("n", "x").build()));

        assertEquals(0, table.size(),
                "it matches the demanded scope on `tenant` and is still refused: its `dir` is unknown, "
                        + "so a {tenant:t2} subscription would receive a row no scope can own");
    }

    /**
     * ...and the same for an INSERT-SHAPED patch, which is the case the host sends through
     * {@code missingParam || outOfScope(requireEvery=true)} when its cache does not hold the key.
     *
     * <p>This was a Major on this MR's review: the store judged it with {@code evictable}, which keeps
     * an unattributable row, so the patch was admitted and could seed a subset-scoped subscription
     * before its demand had ever opened.
     */
    @Test
    void anInsertShapedPatchMissingOneOfTwoParamColumnsIsRefused() {
        final MaterializedTable table = twoParam();

        table.apply(new RecordDelta.Patch(RecordKey.of("ghost"),
                FieldMap.builder().string("tenant", "t2").build()));

        assertEquals(0, table.size(),
                "a patch for a key nothing holds CREATES the row, so it is judged as one");
    }

    /** But a patch onto a row already admitted is still judged leniently, by the merged row. */
    @Test
    void aPatchOntoAHeldUnattributableRowStillLands() {
        final MaterializedTable table = new MaterializedTable("files");
        table.apply(orphan("ghost"));
        table.scopeDemand(PARAMS, Set.of(scope("/home")));

        table.apply(new RecordDelta.Patch(RecordKey.of("ghost"),
                FieldMap.builder().string("n", "updated").build()));

        // The FIELD, not `size()`. A refused patch leaves the row in place, so size is 1 either way —
        // this case asserted that for a round and could not fail, leaving the lenient held-row branch
        // (the strict-vs-lenient distinction rounds 5-6 were about) uncovered. Found by review round 8.
        assertEquals("updated", table.snapshotRows().get(RecordKey.of("ghost")).getString("n"),
                "it passed the door already; refusing its updates would strand it mid-stream");
        assertEquals(1, table.size(), "and it is still the same single row");
    }

    /**
     * A RESEED is fenced like any other write, and what it refuses does not come back.
     *
     * <p><strong>Not reachable in production today</strong>, and an earlier version of this javadoc
     * claimed it was, citing {@code SourceTableFeed} as if its gap re-snapshot went through
     * {@code beginReseed}. It does not — it applies a {@code Clear} plus the snapshot rows — and the
     * single production {@code beginReseed} call site is {@code VirtualTableService}, on a virtual
     * output table, which is deliberately not fenced (#244). So this exercises the primitive for the
     * case #244 will make live, and says what happens then: a row the fence refuses never enters the
     * shadow, and {@code commit()} installs that shortfall as the new truth, with no later delta to
     * correct it, because a snapshot is the whole truth by construction.
     *
     * <p>Which is the right behaviour here (the refused rows are for scopes nothing demands) and is
     * also why the fence and the demand set must not disagree: this is the mechanism by which a
     * disagreement becomes permanent rather than transient. An earlier revision of this MR fenced
     * virtual output tables too, and that is exactly how it emptied them — see
     * {@code MarketDataBackend.tellStores} and #244.
     */
    @Test
    void aReseedIsFencedAndWhatItRefusesDoesNotComeBack() {
        final MaterializedTable table = scoped("/home");

        try (MaterializedTable.ReseedSession session = table.beginReseed()) {
            table.apply(row("a", "/home"));
            table.apply(row("b", "/etc"));
            session.commit();
        }

        assertEquals(1, table.size(),
                "the /etc row never made it into the shadow, and the commit made that the truth");
    }

    private static MaterializedTable twoParam() {
        final MaterializedTable table = new MaterializedTable("files");
        table.scopeDemand(List.of(DIR, "tenant"), Set.of(FieldMap.builder()
                .string(DIR, "/home").string("tenant", "t2").build()));
        return table;
    }

    /**
     * A view that THROWS on one eviction does not leave the other released rows resident.
     *
     * <p>The eviction used to remove, notify, enqueue, next key — so a view throwing on the first
     * released row left every later released row in the table, and skipped even the first row's tap
     * delete. The caller's per-table containment cannot help, because the damage is inside the one
     * table; and the rows that stay are rows the host has already been told to stop streaming, so a
     * re-subscribe seeds from them. That is #242 reached through its own fix, and review round 9 found
     * it.
     *
     * <p>The row filter and comparator a view runs here are caller-supplied, which is why a throw is
     * reachable at all — and why three other sites in this repo already contain it
     * ({@code ConflationScheduler.flush}, {@code Tap.drain}, {@code SourceTableFeed}'s snapshot apply).
     */
    @Test
    void aViewThatThrowsOnAnEvictionDoesNotLeaveTheOtherRowsResident() {
        final MaterializedTable table = scoped("/home", "/etc");
        table.apply(row("a", "/etc"));
        table.apply(row("b", "/etc"));
        table.apply(row("c", "/home"));
        assertEquals(3, table.size(), "premise: three rows across two demanded scopes");
        // Armed only after `createView` has seeded each view from the current rows — it emits those as
        // deltas, so an always-throwing sink would fail the setup rather than the eviction.
        final boolean[] broken = {false};
        final List<RecordKey> healthySaw = new ArrayList<>();
        table.createView(RowFilter.all(), List.of(SortKey.asc("n")), Viewport.of(0, 100),
                delta -> {
                    if (broken[0]) {
                        throw new IllegalStateException("this subscriber is broken");
                    }
                });
        // Registered AFTER the broken one, which is the half the first version of this test missed: it
        // asserted only table residency with a single view, so a fan-out that stopped at the first
        // throw passed. Review round 10 found that.
        table.createView(RowFilter.all(), List.of(SortKey.asc("n")), Viewport.of(0, 100),
                delta -> {
                    if (delta instanceof final ViewDelta.Leave left) {
                        healthySaw.add(left.key());   // a removal, as a VIEW sees it
                    }
                });
        broken[0] = true;

        table.scopeDemand(PARAMS, Set.of(scope("/home")));   // /etc released: a and b must both go

        assertEquals(1, table.size(),
                "both released rows are gone: a throwing view must not strand the ones after it");
        final Set<String> left = table.snapshotRows().values().stream()
                .map(r -> r.getString(DIR)).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("/home"), left, "and what is left is exactly the demanded scope: " + left);
        assertEquals(List.of(RecordKey.of("a"), RecordKey.of("b")), healthySaw,
                "and the HEALTHY view saw both deletes: a view that throws must not cost the views "
                        + "after it their notification, or they keep a deleted row in their membership "
                        + "forever while the table and the taps are correct");
    }

    /**
     * A sink that CLOSES ITS OWN VIEW during an eviction does not abort the rest of the eviction.
     *
     * <p>The table monitor keeps other threads out but is reentrant, so this is reachable from inside
     * {@code onRowChange}: {@code ViewInstance.close} synchronizes on the same table and mutates the
     * {@code views} list the eviction is walking. Iterating it live threw
     * ConcurrentModificationException from outside the per-view catch, so the eviction abandoned this
     * row's tap delete and every later view — rows already gone from the table, taps missing their
     * deletes. #242 again, one level further in than round 10's fix, and found by round 11.
     *
     * <p>The round-10 test could not see this: it throws from a sink but mutates no view list.
     */
    @Test
    void aSinkThatClosesItsOwnViewMidEvictionDoesNotAbortTheRest() {
        final MaterializedTable table = scoped("/home", "/etc");
        table.apply(row("a", "/etc"));
        table.apply(row("b", "/etc"));
        table.apply(row("c", "/home"));
        final List<RecordKey> healthySaw = new ArrayList<>();
        final List<RecordKey> tapSaw = new ArrayList<>();
        final AutoCloseable[] selfClosing = new AutoCloseable[1];
        final boolean[] armed = {false};

        selfClosing[0] = table.createView(RowFilter.all(), List.of(SortKey.asc("n")),
                Viewport.of(0, 100), delta -> {
                    if (armed[0]) {
                        try {
                            selfClosing[0].close();   // reentrant: takes this same table's monitor
                        } catch (final Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                });
        table.createView(RowFilter.all(), List.of(SortKey.asc("n")), Viewport.of(0, 100),
                delta -> {
                    if (delta instanceof final ViewDelta.Leave left) {
                        healthySaw.add(left.key());
                    }
                });
        table.tap(delta -> {
            if (delta instanceof final RecordDelta.Delete deleted) {
                tapSaw.add(deleted.key());
            }
        });
        armed[0] = true;

        table.scopeDemand(PARAMS, Set.of(scope("/home")));

        assertEquals(1, table.size(), "the released rows are gone");
        assertEquals(List.of(RecordKey.of("a"), RecordKey.of("b")), healthySaw,
                "the view registered AFTER the self-closing one still saw both removals");
        assertEquals(List.of(RecordKey.of("a"), RecordKey.of("b")), tapSaw,
                "and the taps still got both deletes — a virtual table reading this one must not be "
                        + "left deriving from rows that are gone");
    }
}
