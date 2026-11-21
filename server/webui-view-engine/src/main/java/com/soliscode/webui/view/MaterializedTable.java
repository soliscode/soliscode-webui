/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.ScopeMembership;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A materialized keyed source table: the current full row per key, kept up to date from a bus
 * {@link RecordDelta} stream (view-engine.md §Materialized table store). {@code Patch} deltas are
 * merged into the stored whole row so views always see complete rows. Each mutation fans out to the
 * pinned {@link ViewInstance}s.
 *
 * <p>M1.5 is a single-writer table guarded by intrinsic locking; shard partitioning and the
 * lock-free per-record path are a later performance milestone (the contract is identical).
 */
public final class MaterializedTable {

    private static final System.Logger LOG = System.getLogger(MaterializedTable.class.getName());

    private final String tableId;
    private final Map<RecordKey, FieldMap> rows = new HashMap<>();
    // Non-null while a reseed is buffering (between beginReseed and commit/abort): applies mutate this shadow
    // instead of the live rows and deliver nothing, so the whole rebuild lands atomically at commit. Guarded
    // by this monitor.
    private @Nullable Map<RecordKey, FieldMap> reseeding;
    private final List<SubscriptionView> views = new ArrayList<>();
    // Raw delta taps (#45): unlike views (which run under the table monitor), a tap is delivered OUTSIDE
    // the monitor, so a downstream consumer that touches another table (e.g. a virtual table's pipeline)
    // can't chain the store's monitor into a cross-table lock. At most one drainer runs per tap (a monitor-
    // guarded flag); a concurrent applier enqueues and returns rather than delivering. Delivery is still
    // inline on the drainer's thread, so a slow listener backpressures that table's ingest — but holds no
    // monitor while it runs (a re-entrant same-table apply from a listener therefore only enqueues).
    private final Set<Tap> taps = new LinkedHashSet<>();
    /**
     * This table's declared param columns, and the scopes (keyed by COLUMN) anything currently demands
     * — the admission fence and the eviction's retained set (#242). Both guarded by this monitor.
     *
     * <p>EMPTY param columns means "not a scoped table", and then neither the fence nor the eviction
     * does anything: every unscoped table, and every table whose owner has not called
     * {@link #scopeDemand}, behaves exactly as before. That is the same early-out
     * {@code SourceIngestBridge} uses, for the same reason — an unscoped table has one scope, "all of
     * it", and there is nothing to admit or evict against.
     */
    private List<String> paramColumns = List.of();
    private Set<FieldMap> demandedByColumn = Set.of();

    /**
     * Creates an empty, unscoped table.
     *
     * @param id the table's id, as named in the metadata
     */
    public MaterializedTable(final String id) {
        this.tableId = id;
    }

    /**
     * Replace what this table's owner says is demanded, and drop the rows nothing wants any more
     * (#242).
     *
     * <p><strong>Why this is ONE call and not two.</strong> The fence and the eviction share a set, and
     * doing them separately leaves a window: evict first and a late delta from a stream the host has
     * not yet closed re-fills the rows; fence first and the eviction reads a set the fence has already
     * moved past. Both happen in one critical section instead, so there is no order to get wrong —
     * which was round 1's Blocker on #242, where a ~150ms demand linger made that window wide enough
     * to lose to reliably.
     *
     * <p><strong>Why it is here and not at the feed.</strong> An earlier design fenced in
     * {@code SourceTableFeed}, which covers the bus but not a virtual table's output: those are written
     * through {@code output::apply} and through {@link #beginReseed}, and rows already resident from
     * before a release stay resident however well the inputs are fenced, because an aggregate carries
     * state. The mutation boundary is the only place every writer passes.
     *
     * <p>Evicted rows are delivered as REMOVALS, exactly as a {@code Delete} is — to views and to taps
     * alike. A store that quietly shrank would leave a live view showing rows it no longer holds, and a
     * virtual table deriving from rows that are gone: the same defect one layer up.
     *
     * @param tableParamColumns this table's param columns; empty disables both the fence and eviction
     * @param demanded          every currently-demanded scope, keyed by row COLUMN (see
     *                          {@link ScopeMembership#byColumn})
     */
    public void scopeDemand(final List<String> tableParamColumns, final Set<FieldMap> demanded) {
        final List<Tap> toDrain = new ArrayList<>();
        synchronized (this) {
            this.paramColumns = List.copyOf(tableParamColumns);
            this.demandedByColumn = Set.copyOf(demanded);
            if (paramColumns.isEmpty()) {
                return;
            }
            final List<RecordKey> gone = new ArrayList<>();
            for (final Map.Entry<RecordKey, FieldMap> row : rows.entrySet()) {
                if (ScopeMembership.evictable(row.getValue(), paramColumns, demandedByColumn)) {
                    gone.add(row.getKey());
                }
            }
            // The SHADOW too, if a reseed is buffering: removing only from `rows` would let the commit
            // install the shadow wholesale and RESURRECT every evicted row, with no later delta to
            // correct it.
            //
            // UNCOVERED BY ANY PRODUCTION PATH TODAY, and the honest statement is that rather than a
            // liveness claim. A fence exists only where `paramColumns` is non-empty, which `tellStores`
            // arranges only for SOURCE stores — and no source store is ever reseeded:
            // `SourceTableFeed` re-snapshots a gap as a `Clear` plus the snapshot rows, not through
            // `beginReseed`, whose single production call site is `VirtualTableService` on a VIRTUAL
            // output table, and those are deliberately not fenced (#244). So `reseeding != null` and a
            // non-empty `paramColumns` cannot both hold yet. This is defence for #244, when virtual
            // outputs are fenced and that combination becomes reachable.
            //
            // An earlier revision asserted the opposite, citing `SourceTableFeed`'s re-snapshot as if it
            // reseeded. Found by review round 8 — the same species as this MR's round-7 lock proof.
            if (reseeding != null) {
                reseeding.entrySet().removeIf(row ->
                        ScopeMembership.evictable(row.getValue(), paramColumns, demandedByColumn));
            }
            // REMOVE EVERYTHING FIRST, then notify, and contain each notification.
            //
            // Interleaving them — remove, notify, enqueue, next key — meant a view that threw on the
            // first released row left every LATER released row resident, and skipped even the first
            // row's tap delete. The caller's per-table containment cannot help: the damage is inside
            // the one table. And the rows that stay are rows the host has already been told to stop
            // streaming, so a re-subscribe seeds from them — #242, reached through its own fix. (Found
            // by review round 9; the row filter and comparator a view runs here are caller-supplied, so
            // a throw is reachable, which is why three other sites in this repo already contain it.)
            //
            // So the map is correct before anything observes it, and one bad subscriber cannot stop the
            // others — or the taps — from seeing the delete.
            final Map<RecordKey, FieldMap> evicted = new LinkedHashMap<>();
            for (final RecordKey key : gone) {
                evicted.put(key, rows.remove(key));
            }
            // The view snapshot is taken ONCE for the whole eviction, not per row: copying per row is
            // an allocation per row on the publish thread while this monitor is held, and an eviction
            // can be the whole table.
            //
            // WHAT CAN MUTATE `views` MID-EVICTION, completely: other threads are fenced by this
            // monitor, so it is only same-thread reentrancy from a callback — and that is broader than
            // the "a sink closes its own view" I first wrote. A sink can close ANY held view, and can
            // create a new flat or tree view. Both are safe here, and for different reasons: a view
            // closed from the snapshot still gets notified (see below), while one CREATED mid-eviction
            // cannot miss anything, because the rows were removed before the snapshot was taken and
            // `createView`/`createTreeView` seed from those already-pruned rows.
            //
            // A view closed mid-eviction still getting notified is harmless, and the reason is not the
            // one I first wrote. `ViewInstance.close` and
            // `TreeViewInstance.close` have no closed flag — they only drop the view from `views` — so
            // such a view does NOT ignore the notification: it runs `onRowChange` and emits. What makes
            // it harmless is one layer further out: the sink `ConflationScheduler.register` hands the
            // view is `delta -> { if (state.active) state.accept(delta); }`, and `deregister` has
            // already set `active = false`, so the delta is dropped there. (Review round 12 caught the
            // wrong reason, and warned it would matter to exactly this hoist. A test sink, having no
            // such flag, does still receive it — which is why the test's healthy view is one that is
            // never closed.) `TreeViewInstance` is the same in every respect that matters here: no
            // closed flag, the same `removeView`, the same sink path.

            final List<SubscriptionView> notifying = List.copyOf(views);
            for (final Map.Entry<RecordKey, FieldMap> row : evicted.entrySet()) {
                notifyEviction(notifying, row.getKey(), row.getValue());
                final RecordDelta delta = new RecordDelta.Delete(row.getKey());
                for (final Tap tap : taps) {
                    if (tap.enqueueAndClaim(delta)) {
                        toDrain.add(tap);
                    }
                }
            }
            if (!gone.isEmpty()) {
                LOG.log(System.Logger.Level.DEBUG, () -> "table " + tableId + " evicted " + gone.size()
                        + " row(s) no demanded scope holds");
            }
        }
        for (final Tap tap : toDrain) {
            tap.drain();
        }
    }

    /**
     * Whether an incoming delta is for a scope nothing demands, and is therefore dropped (#242).
     *
     * <p>Mirrors {@code SourceIngestBridge}'s admission rule one layer up, including the part that was
     * #239's whole subject: a {@code Patch} carries only what MOVED, so it usually cannot be attributed
     * from its own fields. Held key → judge the MERGED row, which is what this store would hold. Not
     * held → the patch inserts, so it must carry its scope like an upsert. Deletes and clears remove
     * rather than add, so there is nothing to admit.
     *
     * <p>Caller holds the monitor: the held-row read and the decision must not straddle a concurrent
     * apply.
     */
    private boolean undemanded(final RecordDelta delta) {
        if (paramColumns.isEmpty()) {
            return false;
        }
        // `reseeding` when a reseed is buffering, for the same reason and with the same caveat as in
        // `scopeDemand`: not reachable for a fenced table today, kept for #244.
        final Map<RecordKey, FieldMap> live = reseeding != null ? reseeding : rows;
        return switch (delta) {
            // ADMISSION, so `inadmissible` and not `evictable`: they differ on the UNATTRIBUTABLE row,
            // which must be refused here and kept once inside. Admitting one puts a row in the table
            // that no scope can own, and a subscriber scoped by a SUBSET of the params then receives it
            // (`inScope` examines only the columns the scope names). The host draws this same line in
            // `SourceIngestBridge.unattributable` — `missingParam(...) || outOfScope(...)` — so a store
            // that admits what the host drops is the lenient end of a divergence, which is #210's shape.
            case RecordDelta.Upsert upsert -> ScopeMembership.inadmissible(
                    upsert.fields(), paramColumns, demandedByColumn);
            case RecordDelta.Patch patch -> {
                final FieldMap held = live.get(patch.key());
                if (held == null) {
                    // INSERT-SHAPED: it CREATES the row, so it is judged as one — the same case the
                    // host sends through `missingParam || outOfScope(requireEvery=true)` when its cache
                    // does not hold the key. A patch carrying some param columns but not all would
                    // otherwise be admitted as "unattributable" and could seed a subset-scoped
                    // subscription before its demand ever opened.
                    yield ScopeMembership.inadmissible(patch.changed(), paramColumns, demandedByColumn);
                }
                // An UPDATE to a row already admitted, judged by the MERGED row: a patch carries only
                // what changed, and the row it lands on has already passed the door. `evictable` here,
                // so a held row that is not attributable is updated rather than stranded mid-stream.
                yield ScopeMembership.evictable(held.merge(patch.changed()), paramColumns,
                        demandedByColumn);
            }
            case RecordDelta.Delete ignored -> false;
            case RecordDelta.Clear ignored -> false;
        };
    }

    /**
     * This table's id.
     *
     * @return the id given at construction
     */
    public String tableId() {
        return tableId;
    }

    /**
     * The number of rows currently held; during a reseed this is still the live (pre-reseed) count.
     *
     * @return the live row count
     */
    public synchronized int size() {
        return rows.size();
    }

    /**
     * Applies one delta to the stored rows, fans the effect out to pinned views, and taps it downstream.
     *
     * @param delta the bus record change; dropped without effect when the scope fence finds it undemanded
     */
    public void apply(final RecordDelta delta) {
        final List<Tap> toDrain = new ArrayList<>();
        synchronized (this) {
            // The fence (#242), BEFORE either path: an undemanded row must not enter the live rows or
            // the reseed shadow. Dropping it in the shadow matters as much — the shadow is installed
            // wholesale at commit, so admitting there is admitting, one step later.
            if (undemanded(delta)) {
                return;
            }
            if (reseeding != null) {
                // A reseed is buffering: mutate the shadow only, deliver nothing. The live rows + subscribers
                // are untouched until commitReseed installs the whole new state atomically.
                applyToRows(reseeding, delta);
                return;
            }
            switch (delta) {
                case RecordDelta.Upsert upsert -> {
                    final FieldMap previous = rows.put(upsert.key(), upsert.fields());
                    notifyChange(upsert.key(), previous, upsert.fields());
                }
                case RecordDelta.Patch patch -> {
                    final FieldMap previous = rows.get(patch.key());
                    // A Patch for an unseen key (no prior Upsert/snapshot) is an ordering anomaly —
                    // it normally signals a gap. M1.5 has no snapshot/gap machinery yet (M4), so we
                    // materialize the patch as the row losslessly; gap detection will firm this up.
                    final FieldMap merged =
                            previous == null ? patch.changed() : previous.merge(patch.changed());
                    rows.put(patch.key(), merged);
                    notifyChange(patch.key(), previous, merged);
                }
                case RecordDelta.Delete delete -> {
                    final FieldMap previous = rows.remove(delete.key());
                    if (previous != null) {
                        notifyChange(delete.key(), previous, null);
                    }
                }
                case RecordDelta.Clear ignored -> {
                    rows.clear();
                    for (final SubscriptionView view : views) {
                        view.onClear();
                    }
                }
            }
            for (final Tap tap : taps) {
                if (tap.enqueueAndClaim(delta)) {
                    toDrain.add(tap); // this thread becomes the sole drainer for this tap
                }
            }
        }
        for (final Tap tap : toDrain) {
            tap.drain(); // outside the monitor
        }
    }

    /**
     * Begin an atomic reseed of this table's contents (#45). Until the returned {@link ReseedSession} is
     * committed, every {@link #apply} mutates a private shadow instead of the live rows and delivers nothing
     * to views or taps; {@link ReseedSession#commit()} then installs the whole new state under the monitor and
     * delivers the MINIMAL diff (old→new) as one batch. So a rebuild of a reused output table lands atomically
     * in the store: the row state transitions old→new under the monitor, so anything that <em>snapshots</em>
     * the table (a new {@link #tap} or {@code createView} attaching mid-reseed) sees the old contents or the
     * new — never a half-built intermediate (e.g. a join's left rows before its right side replays) — and no
     * {@code Clear}-then-resnapshot churn. A tap receives the whole diff as one contiguous batch.
     *
     * <p><b>View-frame atomicity.</b> The view delivery is bracketed with {@link ViewDeltaSink#beginBatch()}/
     * {@link ViewDeltaSink#endBatch()}, so a batching sink (the SWP conflation seam) buffers a view's whole
     * reseed diff and hands it to the scheduler as one atomic, conflated batch — a client observes the old
     * frame or the converged new one during a reseed, never a partial frame.
     *
     * <p>This is a strict paired lifecycle: exactly one reseed at a time (a nested {@code beginReseed} throws),
     * and the session must be committed or closed. Prefer try-with-resources so an abandoned reseed (an
     * exception before commit) auto-aborts — discarding the shadow, leaving the live rows and subscribers
     * untouched.
     *
     * @return the session to commit (or close, to abort) the reseed
     * @throws IllegalStateException if a reseed is already in progress on this table
     */
    public synchronized ReseedSession beginReseed() {
        if (reseeding != null) {
            throw new IllegalStateException("beginReseed while a reseed is already in progress on " + tableId);
        }
        reseeding = new HashMap<>();
        return new ReseedSession();
    }

    /** Install the buffered shadow as the new contents and deliver the minimal diff atomically (one batch). */
    private void commitReseed() {
        final List<Tap> toDrain = new ArrayList<>();
        synchronized (this) {
            final Map<RecordKey, FieldMap> next = reseeding;
            if (next == null) {
                throw new IllegalStateException("commit without an active reseed on " + tableId);
            }
            // Diff old(rows) → new(next), capturing prior values, BEFORE mutating rows — a reentrant read from
            // a view sink below must never observe a partially-updated table, so rows becomes final first.
            final List<Change> diff = reseedDiff(next);
            // Make the new contents final under the monitor, THEN deliver the diff.
            rows.clear();
            rows.putAll(next);
            reseeding = null;
            deliverToViews(diff);
            for (final Change change : diff) {
                final RecordDelta delta = change.current() == null
                        ? new RecordDelta.Delete(change.key())
                        : new RecordDelta.Upsert(change.key(), change.current());
                for (final Tap tap : taps) {
                    if (tap.enqueueAndClaim(delta)) {
                        toDrain.add(tap); // first delta of the batch claims the drainer for this tap
                    }
                }
            }
        }
        for (final Tap tap : toDrain) {
            tap.drain(); // outside the monitor — the whole diff was enqueued as one contiguous batch
        }
    }

    /** The minimal old→new diff: every row the reseed removes, then every row it adds or changes. */
    private List<Change> reseedDiff(final Map<RecordKey, FieldMap> next) {
        final List<Change> diff = new ArrayList<>();
        for (final Map.Entry<RecordKey, FieldMap> row : rows.entrySet()) {
            if (!next.containsKey(row.getKey())) {
                diff.add(new Change(row.getKey(), row.getValue(), null)); // removed by the reseed
            }
        }
        for (final Map.Entry<RecordKey, FieldMap> row : next.entrySet()) {
            final FieldMap previous = rows.get(row.getKey());
            if (previous == null || !previous.equals(row.getValue())) {
                diff.add(new Change(row.getKey(), previous, row.getValue())); // added or changed
            }
        }
        return diff;
    }

    /**
     * Deliver the diff to each view as one bracketed batch, so its sink can hand the whole reseed to the
     * conflation scheduler atomically (no partial frame). endBatch() runs even if a view throws. Caller
     * holds the monitor.
     */
    private void deliverToViews(final List<Change> diff) {
        for (final SubscriptionView view : views) {
            view.beginBatch();
            try {
                for (final Change change : diff) {
                    view.onRowChange(change.key(), change.previous(), change.current());
                }
            } finally {
                view.endBatch();
            }
        }
    }

    /** Discard the buffered reseed, leaving the live rows and subscribers untouched. */
    private synchronized void abortReseed() {
        reseeding = null;
    }

    /** A single old→new row change captured during a reseed commit: {@code current == null} means removed. */
    private record Change(RecordKey key, @Nullable FieldMap previous, @Nullable FieldMap current) {
    }

    /** Applies a delta's row mutation to {@code target} with no delivery (used to buffer a reseed). */
    private static void applyToRows(final Map<RecordKey, FieldMap> target, final RecordDelta delta) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> target.put(upsert.key(), upsert.fields());
            case RecordDelta.Patch patch -> {
                final FieldMap previous = target.get(patch.key());
                target.put(patch.key(), previous == null ? patch.changed() : previous.merge(patch.changed()));
            }
            case RecordDelta.Delete delete -> target.remove(delete.key());
            case RecordDelta.Clear ignored -> target.clear();
        }
    }

    /**
     * A single in-flight atomic reseed (from {@link #beginReseed()}). {@link #commit()} installs the buffered
     * new contents + delivers the diff; {@link #close()} aborts if not committed. Use with try-with-resources.
     */
    public final class ReseedSession implements AutoCloseable {

        private boolean settled;

        /** Creates an unsettled session; {@link MaterializedTable#beginReseed()} is the way to get one. */
        public ReseedSession() {
        }

        /** Install the buffered contents and deliver the minimal diff atomically. */
        public void commit() {
            if (settled) {
                throw new IllegalStateException("reseed session already settled");
            }
            commitReseed();
            settled = true;
        }

        /** Abort the reseed if it was not committed (a no-op after commit) — safe for try-with-resources. */
        @Override
        public void close() {
            if (!settled) {
                abortReseed();
                settled = true;
            }
        }
    }

    /**
     * Attach a raw delta {@code listener} with a consistent initial snapshot (#45): the current rows are
     * delivered as {@code Upsert}s, immediately followed by every subsequent delta — one ordered, gap-free
     * stream, exactly once across the snapshot boundary. Delivery happens OUTSIDE this table's monitor with
     * at most one drainer per tap, so the listener may freely touch other tables. Close the returned handle
     * to detach: the tap is removed and its queue cleared under the monitor, so no delta enqueued after
     * {@code close()} is ever delivered and none is further dequeued — but a delivery already dequeued when
     * {@code close()} runs may still complete (delivery is off-monitor, so it can't be fenced synchronously).
     * The listener must not call this table's {@code apply} synchronously (a re-entrant apply only enqueues
     * for the active drainer — delivered after the current callback returns, never nested); a listener
     * exception is logged and the delta dropped, so ingest and other taps keep running. Used to feed a
     * virtual table off a source (or an upstream virtual table's output) without republishing onto the bus.
     *
     * @param listener receives the snapshot {@code Upsert}s and then every later delta, off the monitor
     * @return the handle whose {@code close()} detaches the tap
     */
    public AutoCloseable tap(final RecordDeltaListener listener) {
        Objects.requireNonNull(listener, "listener");
        final Tap tap = new Tap(listener);
        final boolean drainHere;
        synchronized (this) {
            // Register first (so a concurrent apply queues live deltas AFTER the snapshot), then seed the
            // queue with the current rows as Upserts — the whole ordered stream is drained below.
            taps.add(tap);
            for (final Map.Entry<RecordKey, FieldMap> row : rows.entrySet()) {
                tap.pending.add(new RecordDelta.Upsert(row.getKey(), row.getValue()));
            }
            drainHere = tap.claimDrain();
        }
        if (drainHere) {
            tap.drain(); // outside the monitor: the snapshot, then any live deltas queued since registration
        }
        return tap;
    }

    /**
     * Creates a flat view over this table, seeded from the current rows (emits initial deltas).
     *
     * @param filter the membership predicate
     * @param sort the sort keys, in priority order; ties break by record key
     * @param viewport the initial window of ranks the client sees
     * @param sink receives the view's deltas, called holding this table's monitor
     * @return the registered view; close it to detach
     */
    public synchronized ViewInstance createView(final RowFilter filter, final List<SortKey> sort,
            final Viewport viewport, final ViewDeltaSink sink) {
        final ViewInstance view = new ViewInstance(this, filter, sort, viewport, sink);
        register(view);
        return view;
    }

    /**
     * Creates a hierarchical (tree) view: rows are flattened pre-order over the {@code parentKey}
     * relation, with collapsed subtrees excluded and {@code _sc_depth}/{@code _sc_hasChildren} on each
     * emitted row (view-engine.md §Tree views). Seeded from the current rows.
     *
     * @param parentKeyColumn the column holding each row's parent record key
     * @param sort the sort keys ordering siblings, in priority order
     * @param expanded the keys of the rows whose children are shown at the start
     * @param viewport the initial window of ranks the client sees
     * @param sink receives the view's deltas, called holding this table's monitor
     * @return the registered tree view; close it to detach
     */
    public synchronized TreeViewInstance createTreeView(final String parentKeyColumn,
            final List<SortKey> sort, final java.util.Set<RecordKey> expanded, final Viewport viewport,
            final ViewDeltaSink sink) {
        final TreeViewInstance view = new TreeViewInstance(this, parentKeyColumn, sort, expanded, viewport, sink);
        register(view);
        return view;
    }

    private void register(final SubscriptionView view) {
        views.add(view);
        view.seed(rows);
    }

    /**
     * Tell EVERY view about an eviction, containing each one separately.
     *
     * <p>Not {@link #notifyChange}, which fans out as a single call: a view throwing there skips the
     * views after it, so a healthy subscriber would keep the deleted row in its membership forever
     * while {@code rows} and the taps were correct. Containing per ROW was not enough for the same
     * reason containing per TABLE was not enough for the row loop — the granularity has to match the
     * thing that can fail, and here that is one view. (Review rounds 9 and 10 found those two in turn.)
     *
     * <p>The apply paths deliberately keep the uncontained {@code notifyChange}, and the reason is NOT
     * the one an earlier version of this comment gave. It said a throw there "reaches
     * {@code SourceTableFeed}, which catches it and resnapshots". That is false and review round 11
     * caught it: {@code SourceTableFeed.onDelta} calls {@code target.apply(delta)} with no catch at
     * all, so a throw propagates into the transport's delivery loop — Kafka logs and exits its consumer
     * loop, in-proc propagates to the publisher. The only catch there is around the SNAPSHOT apply, and
     * its recovery is to resume from the stream start, not to resnapshot. (I had conflated the two
     * paths; it is the third false citation of this kind in this MR, and it was in the commit that
     * claimed to carry its proof.)
     *
     * <p>What is actually true, and is enough: the apply path is FAIL-FAST, and failing there is loud —
     * it takes down a delivery loop, which gets noticed and recovered by reconnect. An eviction has no
     * delivery loop to fail; an uncontained throw there just leaves a released scope's rows in place,
     * silently. Loud-and-recoverable versus silent-and-wrong is the asymmetry.
     *
     * <p><strong>What swallowing costs, exactly.</strong> {@code ViewInstance.onRowChange} mutates its
     * membership BEFORE it emits — {@code removeMember} does {@code members.remove} and
     * {@code tree.delete} and emits nothing, and the emits come after — so a sink that throws leaves
     * that view's own state CORRECT, with the row already gone. What is lost is the delta to its
     * client, which is the one failure the protocol already recovers from: a client that missed a delta
     * heals by resnapshot. So this contains a notification loss, not a state divergence, and that is
     * the reason it is safe rather than merely pragmatic.
     */
    private void notifyEviction(final List<SubscriptionView> notifying, final RecordKey key,
            final FieldMap previous) {
        // A SNAPSHOT, never the live `views` list. The table monitor keeps other threads out but is
        // REENTRANT, so a sink can close its own view from inside `onRowChange`: `ViewInstance.close`
        // synchronizes on this same table and reaches `removeView`, mutating the list. Walking the live
        // list then threw ConcurrentModificationException from OUTSIDE the per-view catch below, so
        // `scopeDemand` abandoned that row's tap delete and every later view — rows already gone from
        // `rows`, taps missing their deletes. #242 again, and found by review round 11; the round-10
        // test could not see it because it throws from a sink but mutates no view list.
        for (final SubscriptionView view : notifying) {
            try {
                view.onRowChange(key, previous, null);
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, () -> "table " + tableId + " view rejected the "
                        + "eviction of " + key + "; the row is gone and the other views still see it",
                        e);
            }
        }
    }

    private void notifyChange(final RecordKey key, final @Nullable FieldMap previous,
            final @Nullable FieldMap current) {
        for (final SubscriptionView view : views) {
            view.onRowChange(key, previous, current);
        }
    }

    synchronized Map<RecordKey, FieldMap> snapshotRows() {
        return new HashMap<>(rows);
    }

    synchronized void removeView(final SubscriptionView view) {
        views.remove(view);
    }

    /** A raw delta listener attached via {@link #tap(RecordDeltaListener)}; delivered off the table monitor. */
    @FunctionalInterface
    public interface RecordDeltaListener {
        /**
         * Receives one delta, outside the table's monitor; a {@code RuntimeException} is logged and the delta dropped.
         *
         * @param delta a snapshot {@code Upsert} or a later change to the table
         */
        void onDelta(RecordDelta delta);
    }

    /**
     * One attached tap. Live deltas are queued under the table monitor (a cheap enqueue); exactly one
     * drainer at a time delivers them ({@code draining} guards that, also under the monitor), OUTSIDE the
     * monitor and in FIFO order — so the snapshot replay and every subsequent delta reach the listener once,
     * in order. There is no per-tap delivery lock, so a re-entrant same-table {@code apply} (or fan-out
     * across several taps) can never deadlock: a would-be second drainer just enqueues and the active drainer
     * picks the delta up on its next poll.
     */
    private final class Tap implements AutoCloseable {

        private final RecordDeltaListener listener;
        private final Queue<RecordDelta> pending = new ArrayDeque<>(); // guarded by the table monitor
        private boolean draining; // guarded by the table monitor — one active drainer at a time
        private boolean closed;   // guarded by the table monitor

        private Tap(final RecordDeltaListener recordDeltaListener) {
            this.listener = recordDeltaListener;
        }

        /** Buffer a delta and claim the drainer role if none is active; always called under the monitor. */
        private boolean enqueueAndClaim(final RecordDelta delta) {
            pending.add(delta);
            return claimDrain();
        }

        /** Become the sole drainer iff none is active and the tap is open; always called under the monitor. */
        private boolean claimDrain() {
            if (draining || closed) {
                return false;
            }
            draining = true;
            return true;
        }

        /** Deliver every queued delta in FIFO order, outside the monitor, until the queue drains. */
        private void drain() {
            while (true) {
                final RecordDelta delta;
                synchronized (MaterializedTable.this) {
                    if (closed || pending.isEmpty()) {
                        draining = false; // release the drainer role; a later apply re-claims it
                        return;
                    }
                    delta = pending.poll();
                }
                try {
                    listener.onDelta(delta); // outside the table monitor
                } catch (final RuntimeException e) {
                    // A misbehaving listener must not strand the drainer role (leaving the tap wedged) nor
                    // break ingest / other taps: log, drop the delta, and keep draining.
                    LOG.log(System.Logger.Level.WARNING,
                            "tap listener failed on a delta; dropping it and continuing", e);
                }
            }
        }

        @Override
        public void close() {
            synchronized (MaterializedTable.this) {
                closed = true;
                pending.clear();
                taps.remove(this);
            }
        }
    }
}
