/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ingest bridge ⊕ snapshot cache, end-to-end over the in-proc bus (no Kafka). */
class SourceIngestBridgeTest {

    private static final String TABLE = "table.quotes";
    private static final String GROUP = "group.test";

    private static FieldMap n(final long value) {
        return FieldMap.builder().int64("n", value).build();
    }

    @Test
    void normalizesCallbacksToDeltasAndCacheServesTheSnapshot() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            transport.snapshotServer(TABLE, request -> cache.rows(TABLE));

            final Collector collector = new Collector();
            transport.subscribeRecords(TABLE, collector);

            bridge.onRecord(RecordKey.of("a"), n(1));
            bridge.onRecord(RecordKey.of("b"), n(2));
            bridge.onPatch(RecordKey.of("a"), n(10));
            bridge.onDelete(RecordKey.of("b"));

            // In-proc delivers synchronously, so the four normalized deltas are already here, in order.
            assertEquals(4, collector.deltas.size());
            assertInstanceOf(RecordDelta.Upsert.class, collector.deltas.get(0));
            assertInstanceOf(RecordDelta.Patch.class, collector.deltas.get(2));
            assertInstanceOf(RecordDelta.Delete.class, collector.deltas.get(3));

            // The cache-backed snapshot reflects the final state: a→n=10, b deleted.
            final SnapshotResponse snapshot = transport.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, snapshot.rows().size());
            final TableRecord row = snapshot.rows().get(0);
            assertEquals("a", row.key().value());
            assertEquals(10L, row.fields().getLong("n"));
        }
    }

    @Test
    void clearPublishesClearAndEmptiesTheCache() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            transport.snapshotServer(TABLE, request -> cache.rows(TABLE));
            final Collector collector = new Collector();
            transport.subscribeRecords(TABLE, collector);

            bridge.onRecord(RecordKey.of("a"), n(1));
            bridge.onClear();

            assertTrue(collector.cleared);
            final SnapshotResponse snapshot = transport.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(snapshot.rows().isEmpty(), "Clear emptied the cache");
        }
    }

    @Test
    void aDetachedBridgeDropsEveryCallback() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            transport.snapshotServer(TABLE, request -> cache.rows(TABLE));
            final Collector collector = new Collector();
            transport.subscribeRecords(TABLE, collector);

            bridge.onRecord(RecordKey.of("a"), n(1));
            bridge.detach();
            bridge.onRecord(RecordKey.of("b"), n(2));   // dropped — the bound instance left service
            bridge.onClear();                           // dropped too

            assertEquals(1, collector.deltas.size(), "only the pre-detach record reached the bus");
            assertFalse(collector.cleared, "the post-detach Clear was fenced");
            final SnapshotResponse snapshot = transport.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, snapshot.rows().size(), "the cache reflects only the pre-detach record");
            assertEquals("a", snapshot.rows().get(0).key().value());
        }
    }

    @Test
    void cacheStaysConsistentWithThePublishedStreamUnderConcurrentEmitsAndClears() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            final OrderedCollector published = new OrderedCollector();
            transport.subscribeRecords(TABLE, published);

            final int threadCount = 4;
            final int opsPerThread = 250;
            final Thread[] workers = new Thread[threadCount];
            for (int t = 0; t < threadCount; t++) {
                final int seed = t;
                workers[t] = new Thread(() -> {
                    final Random rnd = new Random(seed);
                    for (int i = 0; i < opsPerThread; i++) {
                        final RecordKey key = RecordKey.of("k" + rnd.nextInt(8));
                        switch (rnd.nextInt(10)) {
                            case 0 -> bridge.onClear();
                            case 1 -> bridge.onDelete(key);
                            case 2, 3 -> bridge.onPatch(key, n(rnd.nextInt(1000)));
                            default -> bridge.onRecord(key, n(rnd.nextInt(1000)));
                        }
                    }
                });
            }
            for (final Thread worker : workers) {
                worker.start();
            }
            for (final Thread worker : workers) {
                worker.join();
            }

            // The cache must equal a replay of exactly what was published, in published order — which
            // holds for any interleaving only because emit() is a serialized cache+publish barrier.
            final LastValueCache replay = new LastValueCache();
            for (final RecordDelta delta : published.snapshot()) {
                replay.apply(delta);
            }
            assertEquals(asMap(replay.rows(TABLE)), asMap(cache.rows(TABLE)),
                    "cache is consistent with the published delta stream");
        }
    }

    private static Map<String, FieldMap> asMap(final List<TableRecord> rows) {
        final Map<String, FieldMap> map = new HashMap<>();
        for (final TableRecord row : rows) {
            map.put(row.key().value(), row.fields());
        }
        return map;
    }

    private static final class OrderedCollector implements RecordHandler {
        private final List<RecordDelta> deltas = new ArrayList<>();

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs, final RecordDelta delta) {
            deltas.add(delta);
        }

        @Override
        public void onClear() {
            deltas.add(new RecordDelta.Clear());
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // not exercised here
        }

        @Override
        public void onStatus(final TableStatus status) {
            // not exercised here
        }

        List<RecordDelta> snapshot() {
            return new ArrayList<>(deltas);
        }
    }

    @Test
    void stampsTheTenureLeaseEpochOnPublishedRecords() {
        final CapturingPublisher fenced = new CapturingPublisher();
        new SourceIngestBridge(TABLE, new LastValueCache(), fenced, new Object(), 7L)
                .onRecord(RecordKey.of("a"), n(1));
        assertEquals(7L, fenced.lastEpoch, "a singleton tenure stamps its lease epoch on every record (#44)");

        final CapturingPublisher unfenced = new CapturingPublisher();
        new SourceIngestBridge(TABLE, new LastValueCache(), unfenced).onRecord(RecordKey.of("b"), n(2));
        assertEquals(0L, unfenced.lastEpoch, "a non-singleton source publishes unfenced (epoch 0)");
    }

    private static final class CapturingPublisher implements RecordPublisher {
        volatile long lastEpoch = -1L;
        /** What was actually PUBLISHED — the only way to see that a delta was admitted, not just that
         *  it left the cache unchanged (#241). */
        final List<RecordDelta> deltas = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void publish(final RecordDelta delta, final long srcTimestampMicros) {
            publish(delta, srcTimestampMicros, 0L);
        }

        @Override
        public void publish(final RecordDelta delta, final long srcTimestampMicros, final long leaseEpoch) {
            lastEpoch = leaseEpoch;
            deltas.add(delta);
        }

        @Override
        public void status(final TableStatus status) {
            // unused
        }

        @Override
        public void close() {
            // unused
        }
    }

    private static final class Collector implements RecordHandler {
        private final List<RecordDelta> deltas = new ArrayList<>();
        private volatile boolean cleared;

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs, final RecordDelta delta) {
            deltas.add(delta);
        }

        @Override
        public void onClear() {
            cleared = true;
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // not exercised here
        }

        @Override
        public void onStatus(final TableStatus status) {
            // not exercised here
        }
    }

    /**
     * A PATCH can insert, so an insert-shaped one must carry the param columns like an upsert — and a
     * later partial patch onto the attributed row is legitimate.
     *
     * <p>{@link LastValueCache} applies a patch with {@code Map.merge}, which creates the row when the
     * key is absent — so exempting every patch (as an earlier version did, on the reasoning that "a
     * patch reaches an existing row") left the identical leak open through a different delta.
     *
     * <p><strong>Now under a REAL scope</strong> (#239). This case used the constructor that leaves
     * {@code openedFor} empty, which made {@code outOfScope} vacuous: it exercised the attribution
     * path while its javadoc described the scoped one, and its second half — the partial patch — had
     * never run under a scope at all. Under one it was DROPPED, the opposite of what this case says
     * and of what three comments in {@code SourceIngestBridge} claimed. Both halves pass here now,
     * which is the point: insert-shaped is still refused, partial is now admitted.
     */
    @Test
    void anInsertShapedPatchWithoutItsParamColumnIsDroppedButAPartialOneIsNot() {
        final LastValueCache scopedCache = new LastValueCache();
        final SourceIngestBridge scoped = new SourceIngestBridge("files", scopedCache,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());

        // No row held for this key, so the patch would INSERT one — and it carries no `dir`.
        scoped.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "orphan").build());
        assertEquals(0, scopedCache.size(), "an insert-shaped patch must not create an orphan row");

        // With the row attributed first, a later patch carrying only `name` is legitimate.
        scoped.onRecord(RecordKey.of("k1"), FieldMap.builder().put("dir", "/home").build());
        scoped.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "real").build());
        assertEquals(1, scopedCache.size());
        assertEquals("real", scopedCache.rows("files").get(0).fields().getString("name"),
                "a patch carrying only what moved must be APPLIED once its row is attributed — it is "
                        + "what the SPI means by a patch, and dropping it empties a panel");
        assertEquals("/home", scopedCache.rows("files").get(0).fields().getString("dir"));
    }

    /**
     * A DELETE of another scope's row is refused (#241).
     *
     * <p>The same shared-cache hazard as #239's patch case, through the other destructive delta: a
     * key held here may belong to a stream this one never opened, and `rows.remove` does not care
     * whose it is.
     */
    @Test
    void aDeleteOfAnotherScopesRowIsRefused() {
        final LastValueCache shared = new LastValueCache();
        final SourceIngestBridge etc = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/etc").build());
        final SourceIngestBridge home = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());

        etc.onRecord(RecordKey.of("k1"), FieldMap.builder()
                .put("dir", "/etc").put("name", "theirs").build());
        home.onDelete(RecordKey.of("k1"));

        assertEquals(1, shared.size(),
                "a stream opened for /home may not delete a row held for /etc");
        assertEquals("theirs", shared.rows("files").get(0).fields().getString("name"));
    }

    /**
     * A delete for a key this cache does NOT hold still goes through — and must (#241).
     *
     * <p>The case an earlier version of this rule refused, on the argument that nothing live could
     * hold such a row. That argument is false: eviction drops a released scope's rows from THIS cache
     * and publishes nothing, while the UI server's {@code MaterializedTable} is a different object
     * with no scope eviction, and a new subscription seeds its view from that store before its scope
     * reaches demand. So an unheld key can be live on a client's screen, and swallowing its delete
     * strands exactly the stale row the guard was imagined to protect.
     *
     * <p>Asserting a no-op on the cache is not the point and would hold either way; what this pins is
     * that the delta is ADMITTED, which is visible only in what was published.
     */
    @Test
    void aDeleteForAnUnheldKeyIsStillPublished() {
        final CapturingPublisher published = new CapturingPublisher();
        final SourceIngestBridge scoped = new SourceIngestBridge("files", new LastValueCache(),
                published, new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());

        scoped.onDelete(RecordKey.of("gone"));

        assertEquals(List.of(new RecordDelta.Delete(RecordKey.of("gone"))), published.deltas,
                "an unheld delete must still be published: a client seeded from the UI server's "
                        + "store can be holding that row, and nothing else will ever remove it (#242)");
    }

    /**
     * A {@code Clear} from a SCOPED stream is refused, and the other scope's rows survive (#241).
     *
     * <p>A Clear carries no key and no scope at any layer — `RecordDelta.Clear`, `onClear()`,
     * `KIND_CLEAR` — and its effect is table-wide: this cache, then the UI server's whole
     * materialization, then every subscriber of the table. One scope resetting all of them is not
     * expressible, so it is refused.
     */
    @Test
    void aClearFromAScopedStreamIsRefused() {
        final LastValueCache shared = new LastValueCache();
        final SourceIngestBridge etc = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/etc").build());
        final SourceIngestBridge home = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());

        etc.onRecord(RecordKey.of("k1"), FieldMap.builder()
                .put("dir", "/etc").put("name", "theirs").build());
        home.onClear();

        assertEquals(1, shared.size(),
                "a scoped stream's Clear must not wipe another scope's rows");
    }

    /**
     * An UNSCOPED table's {@code Clear} still works — the regression this must not cause.
     *
     * <p>`onClear()` is in live use on unscoped tables (`SystemInfoPlugin`'s history tables reset
     * themselves at subscribe), and ADR-0035 is explicit that a change to the published SPI must leave
     * every existing plugin behaving as before. The `paramColumns.isEmpty()` early return is what
     * makes that true; this case is what proves the early return is doing it.
     */
    @Test
    void anUnscopedClearStillClears() {
        final LastValueCache cache = new LastValueCache();
        final SourceIngestBridge unscoped =
                new SourceIngestBridge("notes", cache, new CapturingPublisher());

        unscoped.onRecord(RecordKey.of("k1"), FieldMap.builder().put("name", "a").build());
        assertEquals(1, cache.size());
        unscoped.onClear();

        assertEquals(0, cache.size(), "an unscoped table's Clear is still wholesale, as it always was");
    }

    /**
     * The held-row check compares by {@code ScopeValues}, not {@code equals} (#186, #239).
     *
     * <p>Decimal scope values arrive at whatever scale the source stored, and the scope's side is
     * canonical — so a stream opened for {@code 0.50} must recognise its own row carrying {@code 0.5}.
     * Comparing with {@code equals} would make every partial patch look like another scope's row and
     * drop it, which is the pre-#239 symptom reappearing through a different door.
     *
     * <p>It is discharged by REUSE rather than by a second implementation: {@code heldInScope}
     * delegates to the cache's existing {@code inScope}, the same comparison {@code rows},
     * {@code scopedRows} and {@code evictScope} use. This case pins that the patch path actually goes
     * through it.
     */
    @Test
    void theHeldRowIsRecognisedAcrossDecimalScale() {
        final LastValueCache shared = new LastValueCache();
        final SourceIngestBridge scoped = new SourceIngestBridge("ticks", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("tick"),
                FieldMap.builder().decimal("tick", new java.math.BigDecimal("0.50")).build());

        scoped.onRecord(RecordKey.of("k1"), FieldMap.builder()
                .decimal("tick", new java.math.BigDecimal("0.5")).put("name", "a").build());
        scoped.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "b").build());

        assertEquals("b", shared.rows("ticks").get(0).fields().getString("name"),
                "0.5 and 0.50 are one scope, so the stream's own row must be recognised as its own");
    }

    /**
     * A patch onto a row held for a scope this stream never opened is refused (#239).
     *
     * <p>The hazard the fix had to avoid opening. Every scope of a table shares one cache, so
     * {@code contains(key)} is true for a key ANY stream holds — and "a patch may omit its param
     * columns" taken on its own would let {@code /home}'s stream write into {@code /etc}'s row. The
     * omitted column is answered by the row being landed on, which means the row has to be checked.
     *
     * <p>Note what makes this falsifiable: the patch is applied by the WRONG stream and carries no
     * param column at all, so nothing in the delta itself could ever reveal the scope. Only consulting
     * the held row can.
     */
    @Test
    void aPatchOntoAnotherScopesRowIsRefused() {
        final LastValueCache shared = new LastValueCache();
        final SourceIngestBridge etc = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/etc").build());
        final SourceIngestBridge home = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());

        etc.onRecord(RecordKey.of("k1"), FieldMap.builder()
                .put("dir", "/etc").put("name", "theirs").build());
        assertEquals(1, shared.size());

        home.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "mine").build());

        assertEquals("theirs", shared.rows("files").get(0).fields().getString("name"),
                "a stream opened for /home may not patch a row held for /etc, even with a delta that "
                        + "names no param column — the row it lands on is what says whose it is");
    }

    /**
     * A patch cannot inherit an UNATTRIBUTABLE row — one in the cache with no param column at all.
     *
     * <p>That state is reachable, not hypothetical: {@code evictScope} deliberately keeps such a row
     * rather than deleting data nobody can attribute
     * ({@code LastValueCacheTest.aRowMissingTheParamColumnSurvivesEviction}). Since the row belongs to
     * no scope, no stream may claim it by patching it — and `heldInScope` answers false because
     * {@code ScopeValues.matches(null, …)} is false, which is the fail-closed direction arriving for
     * free rather than by a special case.
     *
     * <p>Behaviour here is unchanged by #239: before it, the patch was refused because it omitted the
     * column; now it is refused because the row it lands on cannot be shown to be this stream's. Same
     * outcome, and worth a case because the REASON moved.
     */
    @Test
    void aPatchOntoAnUnattributableRowIsRefused() {
        final LastValueCache shared = new LastValueCache();
        // Seeded directly, as the eviction case does: no bridge would admit this row.
        shared.apply(new RecordDelta.Upsert(RecordKey.of("k1"),
                FieldMap.builder().put("name", "orphan").build()));
        final SourceIngestBridge scoped = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());

        scoped.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "claimed").build());

        assertEquals("orphan", shared.rows("files").get(0).fields().getString("name"),
                "a row that belongs to no scope is not this stream's to adopt by patching it");
    }

    /**
     * Two OVERLAPPING scopes may both patch one row, because membership is not exclusive ownership.
     *
     * <p>A scope is a {@link FieldMap} and {@code {dir}} is a subset of {@code {dir, depth}}, which is
     * why {@code evictScope} asks what is still retained rather than arguing about shapes. So the
     * check above has to be MEMBERSHIP: a rule written around disjointness would refuse the narrower
     * stream's perfectly good patch.
     */
    @Test
    void aNarrowerAndABroaderScopeMayBothPatchTheSameRow() {
        final LastValueCache shared = new LastValueCache();
        final SourceIngestBridge broad = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());
        final SourceIngestBridge narrow = new SourceIngestBridge("files", shared,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").put("depth", 2L).build());

        broad.onRecord(RecordKey.of("k1"), FieldMap.builder()
                .put("dir", "/home").put("depth", 2L).put("name", "a").build());
        narrow.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "b").build());

        assertEquals("b", shared.rows("files").get(0).fields().getString("name"),
                "the narrower scope's row IS a member of its scope, so its partial patch stands");
    }

    /**
     * A PATCH that moves a row to another scope is refused.
     *
     * <p>A patch onto an existing row is exempt from the ATTRIBUTION check — that row was attributed
     * when it arrived, and a patch legitimately carries only what changed. It is NOT exempt from the
     * SCOPE check: a patch carrying a param column with a different value moves the row into a scope
     * this stream never opened, and lands it in the table's SHARED cache where another subscriber
     * reads it as its own data. Exempting every patch left that open.
     */
    @Test
    void aPatchThatMovesARowToAnotherScopeIsRefused() {
        final LastValueCache scopedCache = new LastValueCache();
        final SourceIngestBridge scoped = new SourceIngestBridge("files", scopedCache,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"),
                FieldMap.builder().put("dir", "/home").build());

        scoped.onRecord(RecordKey.of("k1"), FieldMap.builder().put("dir", "/home").build());
        assertEquals(1, scopedCache.size());

        scoped.onPatch(RecordKey.of("k1"), FieldMap.builder().put("dir", "/etc").build());
        assertEquals("/home", scopedCache.rows("files").get(0).fields().getString("dir"),
                "a stream opened for /home may not move a row into /etc");
    }

    /**
     * A MIS-KEYED scope fails closed — it empties the panel rather than admitting everything.
     *
     * <p>The row carries the param's COLUMN (`process_id`), so the attribution check passes and cannot
     * see this. The scope, wrongly, is keyed by the param's ID (`pid`) — which is what a caller that
     * forgot to translate ids to columns produces. The old check asked "is this column present and
     * different?", so an absent column meant "no opinion" and every row was admitted under a scope
     * that matched nothing.
     *
     * <p>Failing closed is the deliberate choice: an empty panel is noticed and a silently-unscoped
     * one is not. An earlier version of this test used a row missing the param column entirely, which
     * the ATTRIBUTION check already refuses — so it passed with this guard removed and pinned nothing.
     */
    @Test
    void aScopeKeyedByTheWrongNameRefusesRowsRatherThanAdmittingThemAll() {
        final LastValueCache scopedCache = new LastValueCache();
        final SourceIngestBridge scoped = new SourceIngestBridge("files", scopedCache,
                new CapturingPublisher(), new Object(), 0L, List.of("process_id"),
                FieldMap.builder().put("pid", 1L).build());

        scoped.onRecord(RecordKey.of("k1"), FieldMap.builder().put("process_id", 2L).build());

        assertEquals(0, scopedCache.size(),
                "a row that cannot be shown to belong to this scope is not this stream's to publish");
    }
}
