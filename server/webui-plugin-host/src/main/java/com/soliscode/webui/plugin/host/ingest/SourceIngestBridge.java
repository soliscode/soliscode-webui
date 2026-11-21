/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.util.List;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.ScopeValues;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.transport.spi.RecordPublisher;

/**
 * Bridges a plugin's {@link SubscriptionListener} callbacks to the Internal Bus (plugin-host.md):
 * normalizes each callback into a {@link RecordDelta} and publishes it through the table's
 * {@link RecordPublisher} (the transport assigns the per-(table,partition) seq), while keeping the
 * {@link LastValueCache} that backs snapshot serving in step.
 *
 * <p>Each record updates the cache <em>before</em> it is published, so the cache never lags the
 * transport's seq counters — a snapshot taken concurrently with ingest still reflects every emitted
 * record up to its watermark (the {@code SnapshotProvider} contract). The cache-then-publish pair is
 * serialized on a {@code writeLock} so it is atomic against a table-wide {@code Clear}: without that, a
 * keyed emit could clear-the-cache then publish (a different thread's {@code onClear} slipping in
 * between), leaving a record counted in the watermark but absent from the rows — lost on resume.
 * (Per-key ordering is the plugin's obligation; the SPI leaves keyless {@code onClear} free to race
 * keyed calls, so the host draws the barrier.)
 *
 * <p>A bridge is bound to one plugin instance's subscription. When that instance leaves service (restart
 * or stop) the host {@link #detach() detaches} the bridge, after which every callback is dropped — so an
 * abandoned/hung instance that keeps ticking cannot publish stale records over its replacement. Sharing
 * one {@code writeLock} across all bridges of a table makes that fence airtight: cache writes are
 * serialized table-wide, so at most one already-in-flight emit can complete after {@code detach()} (a
 * benign late record, idempotent under keyed last-value), and a fenced bridge never writes concurrently
 * with the fresh instance's bridge. Pass a per-table shared lock for that; the single-arg lock (the
 * default ctor) is for a standalone bridge with no replacement.
 */
public final class SourceIngestBridge implements SubscriptionListener {

    private static final System.Logger LOG = System.getLogger(SourceIngestBridge.class.getName());

    private final String tableId;
    private final LastValueCache cache;
    private final RecordPublisher publisher;
    private final Object writeLock;
    // The active singleton tenure's lease epoch (issue #44), stamped on every published record so a
    // subscriber fences a superseded holder's records; 0 for a non-singleton source (unfenced). Constant
    // for the bridge's life — a new tenure is always a fresh bridge (one-shot activation).
    private final long leaseEpoch;
    /** The table's declared param columns (ADR-0035 §3); empty for an unscoped table. */
    private final List<String> paramColumns;
    /** The scope this stream was opened for, keyed by COLUMN; empty for an unscoped stream. */
    private final FieldMap scope;
    private volatile boolean detached;
    /** One warning per bridge for a malformed row — a broken plugin must not also flood the log. */
    private volatile boolean warnedUnattributable;
    /** Likewise for a row belonging to a scope this stream never asked for. */
    private volatile boolean warnedOutOfScope;
    /** Likewise for a patch onto a row held for a scope this stream never opened (#239). */
    private volatile boolean warnedForeignPatch;
    /** Likewise for a delete of another scope's row, and for a Clear on a scoped stream (#241). */
    private volatile boolean warnedForeignDelete;
    private volatile boolean warnedScopedClear;

    /**
     * A standalone, unscoped, unfenced bridge with a lock of its own (no replacement bridge to fence).
     *
     * @param table           the table this bridge publishes, as named in the metadata
     * @param lastValueCache  the table's cache, updated before each publish
     * @param recordPublisher the table's bus publisher
     */
    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher) {
        this(table, lastValueCache, recordPublisher, new Object(), 0L);
    }

    /**
     * An unscoped bridge for a non-singleton source (lease epoch 0).
     *
     * @param table           the table this bridge publishes, as named in the metadata
     * @param lastValueCache  the table's cache, updated before each publish
     * @param recordPublisher the table's bus publisher
     * @param tableWriteLock  the lock shared by every bridge of the table, serializing cache-then-publish
     */
    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher, final Object tableWriteLock) {
        this(table, lastValueCache, recordPublisher, tableWriteLock, 0L);
    }

    /**
     * An unscoped bridge (a table with no param columns).
     *
     * @param table           the table this bridge publishes, as named in the metadata
     * @param lastValueCache  the table's cache, updated before each publish
     * @param recordPublisher the table's bus publisher
     * @param tableWriteLock  the lock shared by every bridge of the table, serializing cache-then-publish
     * @param tenureLeaseEpoch the singleton tenure's lease epoch stamped on each record; 0 for a
     *                         non-singleton source
     */
    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher, final Object tableWriteLock, final long tenureLeaseEpoch) {
        this(table, lastValueCache, recordPublisher, tableWriteLock, tenureLeaseEpoch, List.of());
    }

    /**
     * A bridge for a whole-table stream of a table that may declare param columns.
     *
     * @param table           the table this bridge publishes, as named in the metadata
     * @param lastValueCache  the table's cache, updated before each publish
     * @param recordPublisher the table's bus publisher
     * @param tableWriteLock  the lock shared by every bridge of the table, serializing cache-then-publish
     * @param tenureLeaseEpoch the singleton tenure's lease epoch stamped on each record; 0 for a
     *                         non-singleton source
     * @param scopeColumns the table's declared param columns, which every row of a scoped table must
     *                     carry so its scope can be derived (ADR-0035 §3)
     */
    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher, final Object tableWriteLock,
            final long tenureLeaseEpoch, final List<String> scopeColumns) {
        this(table, lastValueCache, recordPublisher, tableWriteLock, tenureLeaseEpoch, scopeColumns,
                FieldMap.empty());
    }

    /**
     * A bridge for one scope's stream.
     *
     * @param table           the table this bridge publishes, as named in the metadata
     * @param lastValueCache  the table's cache, updated before each publish
     * @param recordPublisher the table's bus publisher
     * @param tableWriteLock  the lock shared by every bridge of the table, serializing cache-then-publish
     * @param tenureLeaseEpoch the singleton tenure's lease epoch stamped on each record; 0 for a
     *                         non-singleton source
     * @param scopeColumns the table's declared param columns, which every row of a scoped table must
     *                     carry so its scope can be derived (ADR-0035 §3)
     * @param openedFor    the scope this stream was opened for, keyed by column — rows disagreeing
     *                     with it are not this stream's to publish
     */
    public SourceIngestBridge(final String table, final LastValueCache lastValueCache,
            final RecordPublisher recordPublisher, final Object tableWriteLock,
            final long tenureLeaseEpoch, final List<String> scopeColumns, final FieldMap openedFor) {
        this.scope = Objects.requireNonNull(openedFor, "openedFor");
        this.paramColumns = List.copyOf(scopeColumns);
        this.tableId = Objects.requireNonNull(table, "table");
        this.cache = Objects.requireNonNull(lastValueCache, "lastValueCache");
        this.publisher = Objects.requireNonNull(recordPublisher, "recordPublisher");
        this.writeLock = Objects.requireNonNull(tableWriteLock, "tableWriteLock");
        this.leaseEpoch = tenureLeaseEpoch;
    }

    /**
     * The table this bridge publishes.
     *
     * @return the table id, as named in the metadata
     */
    public String tableId() {
        return tableId;
    }

    /**
     * Fence this bridge: subsequent callbacks are dropped (the bound instance is leaving service). Cheap
     * and non-blocking — it never waits on the {@code writeLock}, so it is safe to call from the
     * supervisor's transition path. Idempotent.
     */
    public void detach() {
        detached = true;
    }

    @Override
    public void onRecord(final RecordKey key, final FieldMap fields) {
        emit(new RecordDelta.Upsert(key, fields));
    }

    @Override
    public void onPatch(final RecordKey key, final FieldMap changed) {
        emit(new RecordDelta.Patch(key, changed));
    }

    @Override
    public void onDelete(final RecordKey key) {
        emit(new RecordDelta.Delete(key));
    }

    @Override
    public void onClear() {
        emit(new RecordDelta.Clear());
    }

    // Serialized on the shared writeLock so cache-apply + publish is atomic against a concurrent Clear
    // (see class javadoc) and against another bridge of the same table. The detached check is inside the
    // lock so a fence applies the moment no in-flight emit holds it.
    private void emit(final RecordDelta delta) {
        synchronized (writeLock) {
            if (detached) {
                return;
            }
            // Inside the lock because the check reads the cache: whether a patch INSERTS depends on
            // what is held, and that must not change under it.
            if (unattributable(delta)) {
                return;
            }
            cache.apply(delta);
            publisher.publish(delta, nowMicros(), leaseEpoch);
        }
    }

    /**
     * Whether a row cannot be attributed to a scope, and is therefore dropped.
     *
     * <p>ADR-0035 §3 requires every param to be a column so a row's scope is derivable from it. A row
     * of a scoped table that omits one belongs to no scope: it would never be evicted when its scope
     * was released, and would sit in whole-table snapshots attributable to nobody — a leak that
     * outlives every subscription that could explain it. The plugin is broken, so the row is dropped
     * and said so once, rather than admitted and quietly kept forever.
     *
     * <p><strong>A patch can insert.</strong> {@link LastValueCache} applies one with
     * {@code Map.merge}, which creates the row when the key is absent — so a patch for a key nobody
     * holds is an upsert wearing a patch's clothes, and must carry the param columns like one. A patch
     * onto a row already held is exempt: that row was attributed when it arrived, and a patch
     * legitimately carries only what changed. Deletes and clears remove rather than add.
     */
    private boolean unattributable(final RecordDelta delta) {
        if (paramColumns.isEmpty()) {
            return false;
        }
        return switch (delta) {
            case RecordDelta.Upsert upsert -> missingParam(upsert.key(), upsert.fields())
                    || outOfScope(upsert.key(), upsert.fields(), true);
            case RecordDelta.Patch patch -> patchRefused(patch);
            case RecordDelta.Delete delete -> deleteRefused(delete);
            // A CLEAR CANNOT BE SCOPED, so a scoped stream may not send one (#241). It carries no key
            // and no scope — not in `RecordDelta.Clear`, not in the SPI's `onClear()`, not in the
            // wire's `KIND_CLEAR` — and its effect is table-wide at every layer: this cache, then the
            // UI server's whole `MaterializedTable` via `SourceTableFeed.onClear`, then every client
            // subscribed to the table whatever scope it asked for. One scope's source resetting all of
            // them is not a thing the SPI can express, so it is refused rather than reinterpreted.
            //
            // Reinterpreting it as "clear MY scope" would need a scope on the wire, i.e. a protocol
            // change plus UI-server and client work — a different slice. Refusing says what is true
            // today, and an unscoped table is untouched by the early return above, which is where
            // `onClear` is actually used (SystemInfoPlugin's history tables).
            case RecordDelta.Clear ignored -> refuseScopedClear();
        };
    }

    /**
     * Whether a DELETE is refused: only when the row it would remove is demonstrably SOMEONE ELSE'S
     * (#241).
     *
     * <p>Three cases, and only the middle one is refused:
     *
     * <ul>
     *   <li><strong>held, and a member of this stream's scope</strong> — the normal case;</li>
     *   <li><strong>held by another scope</strong> — refused. The cache is shared table-wide, so a key
     *       held here may belong to a stream this one never opened, and deleting it would destroy
     *       another subscriber's data;</li>
     *   <li><strong>not held at all</strong> — ALLOWED, unchanged from before #241.</li>
     * </ul>
     *
     * <p><strong>Why the third case passes, which is not the obvious choice.</strong> Refusing it
     * would STRAND a row a client can still see. Eviction removes a released scope's rows from this
     * cache and publishes nothing (`LastValueCache.evictScope`: "a local eviction, not a deletion"),
     * but the UI server's {@code MaterializedTable} is a different object with no scope eviction at
     * all — and a new subscription seeds its view from that store BEFORE its scope reaches demand
     * ({@code ResumableSession} creates the view, then runs {@code onScopesChanged} outside the lock).
     * So a key absent here can be live on a client's screen, and the delete that would remove it is
     * the one this guard would have swallowed. An earlier version of this rule refused it on the
     * argument that "demand follows subscriptions, so nothing live holds it" — which is false for
     * exactly that reason.
     *
     * <p>It also keeps the host honest about its own deltas: the pull driver computes its diff from
     * {@code cache.scopedRows(...)} and then emits each delete separately, with no lock spanning the
     * two, so a key it decided was gone may have moved by the time this runs. Under the rule above
     * such a delete is refused only if the row is now someone else's — which is the right answer
     * anyway — rather than because the cache no longer holds it.
     */
    private boolean deleteRefused(final RecordDelta.Delete delete) {
        if (!cache.contains(delete.key()) || cache.heldInScope(delete.key(), scope)) {
            return false;
        }
        if (!warnedForeignDelete) {
            warnedForeignDelete = true;
            LOG.log(System.Logger.Level.WARNING, () -> "table " + tableId
                    + " deleted a row held for a scope this stream did not open (it asked for " + scope
                    + ") — a source may only delete what it serves; dropped. Key: " + delete.key());
        }
        return true;
    }

    /** Refuse a table-wide {@code Clear} from a scoped stream, warning once. */
    private boolean refuseScopedClear() {
        if (!warnedScopedClear) {
            warnedScopedClear = true;
            LOG.log(System.Logger.Level.WARNING, () -> "table " + tableId
                    + " sent onClear() on a SCOPED stream (opened for " + scope + ") — a Clear is"
                    + " table-wide at every layer and would reset every other scope's subscribers,"
                    + " so it cannot be honoured for one scope; dropped. Delete the rows this scope"
                    + " no longer has instead (ADR-0035 §3, #241)");
        }
        return true;
    }

    /**
     * Whether a PATCH is refused, in the three cases a patch can be in (#239).
     *
     * <p>A patch carries only what MOVED — that is what the SPI means by one — so it generally cannot
     * be attributed from its own fields. Where its scope comes from therefore depends on whether the
     * row is already held:
     *
     * <ul>
     *   <li><strong>not held</strong> — the patch INSERTS. {@link LastValueCache#apply} merges with
     *       {@code Map.merge}, which creates the row when the key is absent, so this is an upsert
     *       wearing a patch's clothes and must carry its scope like one.</li>
     *   <li><strong>held, and the row is a member of this stream's scope</strong> — legitimate. Only
     *       the param columns the patch actually CARRIES are checked, because one it omits is
     *       answered by the row it is landing on.</li>
     *   <li><strong>held, but the row is not in this scope</strong> — refused. The cache is shared
     *       table-wide, so a key held here may belong to a stream this one never opened, and a patch
     *       that could not be attributed from its own fields must not inherit someone else's.</li>
     * </ul>
     *
     * <p>Before #239 all three collapsed into one strict check, because {@code outOfScope} treats an
     * absent column as out-of-scope — so an ordinary partial patch was DROPPED under any non-empty
     * scope, which is every scope production has. Three comments in this file and
     * {@code anInsertShapedPatchWithoutItsParamColumnIsDropped} all said the opposite was intended;
     * that test passed only because it left {@code openedFor} empty, making the check vacuous.
     *
     * <p>Reads the cache under the {@code writeLock} its caller already holds — the same read
     * {@code contains} was already doing, for the same reason.
     */
    private boolean patchRefused(final RecordDelta.Patch patch) {
        if (!cache.contains(patch.key())) {
            return missingParam(patch.key(), patch.changed())
                    || outOfScope(patch.key(), patch.changed(), true);
        }
        // No `paramColumns.isEmpty()` guard: `unattributable` returns early for an unscoped table, so
        // this method is only ever reached for a scoped one. A condition that cannot be false reads as
        // load-bearing and is not, which is its own small cost.
        if (!cache.heldInScope(patch.key(), scope)) {
            if (!warnedForeignPatch) {
                warnedForeignPatch = true;
                LOG.log(System.Logger.Level.WARNING, () -> "table " + tableId
                        + " patched a row held for a scope this stream did not open (it asked for "
                        + scope + ") — a patch carries only what changed, so it cannot be attributed"
                        + " on its own and must not inherit another scope's row; dropped. Key: "
                        + patch.key());
            }
            return true;
        }
        return outOfScope(patch.key(), patch.changed(), false);
    }

    /**
     * Whether a row belongs to a scope this stream did not open.
     *
     * <p>A source is asked for one scope and is supposed to answer with it. One that returns rows from
     * another — a bug, or a source that ignored its params — would otherwise land them in the table's
     * SHARED cache, where they are indistinguishable from rows a different subscriber legitimately
     * demanded: the contamination is not confined to the stream that caused it, and the other scope's
     * subscriber sees them as its own data. The view-side predicate hides them from *this*
     * subscription and is no help at all to that one, so they are refused here, at the only point
     * that knows which scope was asked for.
     */
    private boolean outOfScope(final RecordKey key, final FieldMap fields, final boolean requireEvery) {
        for (final String column : scope.columns()) {
            if (!requireEvery && !fields.has(column)) {
                // A PATCH that omits a param column says nothing about scope, and the row it lands on
                // has already been checked (#239). Only a column it CARRIES can move the row.
                continue;
            }
            final Object got = fields.get(column);
            final Object want = Objects.requireNonNull(scope.get(column),
                    "a FieldMap holds no null values, and column is one of the scope's columns");
            // ABSENT counts as out of scope, not as "no opinion". A row that does not carry the
            // column this stream is scoped by cannot be shown to belong to it, and admitting it is
            // the fail-OPEN direction — it is also exactly what a mis-keyed scope (ids where columns
            // were meant) looks like, so treating absence as a pass would let that mistake through
            // silently rather than emptying the panel and being noticed.
            // ScopeValues, not equals (#186): the scope's decimal is canonical and the row's carries
            // the source's scale. This is the FIRST of the comparisons and the one that drops the row
            // outright, so leaving it on equals would empty the panel however lenient the ones below.
            if (!ScopeValues.matches(got, want)) {
                if (!warnedOutOfScope) {
                    warnedOutOfScope = true;
                    LOG.log(System.Logger.Level.WARNING, () -> "table " + tableId
                            + " returned a row whose " + column + " is " + got
                            + " on a stream opened for " + want
                            + " — a source must answer with the scope it was asked for; dropped."
                            + " Key: " + key);
                }
                return true;
            }
        }
        return false;
    }

    /** True when {@code fields} omits a declared param column, warning once per bridge. */
    private boolean missingParam(final RecordKey key, final FieldMap fields) {
        for (final String column : paramColumns) {
            if (fields.get(column) == null) {
                if (!warnedUnattributable) {
                    warnedUnattributable = true;
                    LOG.log(System.Logger.Level.WARNING, () -> "table " + tableId
                            + " received a row without its param column '" + column
                            + "' — it belongs to no scope and is dropped; a scoped table's rows must"
                            + " carry every declared param (ADR-0035 §3). Key: " + key);
                }
                return true;
            }
        }
        return false;
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }
}
