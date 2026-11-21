/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A pull source that WATCHES: it signals staleness and expects to be told when a scope closes
 * (ADR-0035 slice 9).
 *
 * <p>No bundled source uses either method — the filesystem watch is deferred, and measured to be a
 * poll on macOS — so this is the slice's exerciser, as 5c-ii's truncating fixture was for the read
 * set. It is deliberately a REAL plugin driven through the REAL host: a hand-made call into the
 * runtime would start one step downstream of the wiring this slice adds.
 *
 * <p>It keeps the {@link FieldMap} it was handed in {@code snapshot} and invalidates with THAT object,
 * which is what the SPI tells an implementer to do — and what makes the round trip a test of scope
 * identity rather than of two separately-built maps that happen to agree.
 */
public final class WatchingPullPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "test.watching-pull";

    /** Reads per scope key, so "that scope and no other" is assertable. */
    public static final Map<String, Integer> READS = new ConcurrentHashMap<>();
    /**
     * Reads that are PAST the {@link #hold} latch, per scope dir (#229).
     *
     * <p>{@link #READS} counts a read when it STARTS — several statements before the latch is read —
     * so a test that installs a latch after seeing {@code READS} go up can catch the very read it
     * just watched begin. That read then blocks for the latch's full ten seconds, the next read never
     * runs because the scope serialises them, and the failure surfaces as a later `awaitReads` timing
     * out with no apparent cause. Rare, because the window is two statements wide; invisible, because
     * the test that loses the race is not the one that installed the latch.
     *
     * <p>A read counted HERE can no longer be held, which is the thing a test actually needs to know
     * before arming one.
     */
    public static final Map<String, Integer> PAST_HOLD = new ConcurrentHashMap<>();
    /** Scopes released, in order. */
    public static final List<FieldMap> RELEASED = new CopyOnWriteArrayList<>();
    /** Push subscriptions closed — the signal a push source ALREADY has for a release. */
    public static final AtomicInteger SUBSCRIPTIONS_CLOSED = new AtomicInteger();
    /** What the last read observed — the half a read COUNT cannot see. */
    public static final AtomicInteger LAST_SEEN = new AtomicInteger();

    /** The value the next snapshot reports; a burst bumps it so the trailing read can be checked. */
    static final AtomicInteger REPORTED = new AtomicInteger();

    /** Non-null holds every read open, so a test can invalidate while one is running. */
    static volatile CountDownLatch hold;
    /** The live instance, so a test can make it signal. */
    static volatile WatchingPullPlugin instance;

    private static final Map<String, FieldMap> HANDED = new ConcurrentHashMap<>();

    private PluginContext ctx;

    public WatchingPullPlugin() {
    }

    /**
     * Tear the statics down, and RELEASE ANY PARKED READ LAST (#232).
     *
     * <p>The order is the whole of this method, and it has two halves. The GUARD IS ARMED FIRST and
     * the RELEASE COMES LAST; the clears sit between them, where nothing can observe them.
     *
     * <p>A read parked on {@link #hold} wakes inside {@code snapshot} and asks {@code this != instance}.
     * The countdown used to come three statements before {@code instance = null}, so the read it
     * released passed a guard armed specifically against it and repopulated what the clears had just
     * emptied: {@code PAST_HOLD} came back as {@code {a=1}} and
     * {@code aReadReleasedByTeardownDoesNotRepopulateTheCountersItCleared} failed about one run in
     * twenty. The invariant the second guard documents — "reset() clears these maps and only THEN
     * counts the latch down" — was true of the MAPS and false of {@code instance}, the one field the
     * guard actually reads.
     *
     * <p><b>Arming first is the fix; releasing last is the shape.</b> Measured, not assumed: with
     * {@code instance} nulled first, the early release no longer reproduces even with a park in its
     * window, so the null alone is sufficient. It has to be FIRST rather than merely before the
     * release, because a park can also end by TIMEOUT or by a test's own {@code countDown}, and
     * neither carries a happens-before edge from anything here — a null published after the clears
     * leaves a window those wakes land in, every run with a 200ms park widening it (MR review).
     *
     * <p>The countdown stays last anyway. It costs nothing, it keeps released work from running
     * concurrently with the clears at all rather than relying on one guard to make that harmless, and
     * it is the rule #231 established in this module's other fixture: a release is the last thing a
     * teardown does.
     */
    static void reset() {
        // FIRST, not merely before the release: a parked read can also wake by TIMEOUT or by a test's
        // own countDown, and neither carries a happens-before edge from anything this method does. A
        // null published after the clears leaves a window in which such a read passes the guard and
        // repopulates them — small, and it reproduced every run with a 200ms park widening it. Armed
        // from the first statement, the guard covers every way of waking rather than one of them.
        instance = null;   // ...so a stale instance's late release is dropped rather than recorded
        READS.clear();
        PAST_HOLD.clear();
        RELEASED.clear();
        HANDED.clear();
        LAST_SEEN.set(0);
        REPORTED.set(0);
        SUBSCRIPTIONS_CLOSED.set(0);
        final CountDownLatch held = hold;
        hold = null;       // cleared before the release, so a read ARRIVING now does not park either
        if (held != null) {
            held.countDown();   // LAST — see above
        }
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 5, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
    }

    @Override
    public void scopeReleased(final TableSpec table, final FieldMap params) {
        if (this != instance) {
            // A stale instance's late release must not be recorded against the next test. The host
            // schedules this and closes its scheduler with shutdownNow(), which does not await, so a
            // task already dispatched can outlive the reset that cleared these statics.
            return;
        }
        RELEASED.add(params);
    }

    /**
     * A real push subscription, so a PUSH table can actually be opened.
     *
     * <p>Without it the host's push open throws {@code UnsupportedOperationException} from the SPI
     * default, no {@code open} entry is created, and a test asserting "a push release does not signal"
     * passes because nothing was ever released — which is how the rule went unimplemented and untested
     * at the same time.
     */
    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        return SUBSCRIPTIONS_CLOSED::incrementAndGet;
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final String dir = request.params().has("dir") ? request.params().getString("dir") : "?";
        if (this != instance) {
            // Same guard as scopeReleased, for the same reason: a read still in flight at teardown
            // would otherwise bump these counters after reset() cleared them. Harmless today, because
            // every assertion is relative to a locally-read baseline — which is exactly the kind of
            // "harmless today" that stops being true when someone writes an absolute assertion.
            return empty();
        }
        READS.merge(dir, 1, Integer::sum);
        // Kept so the test can invalidate with the OBJECT the host gave, which is what the SPI says to
        // do and what makes the scope compare equal.
        HANDED.put(dir, request.params());
        final CountDownLatch held = hold;
        if (held != null) {
            try {
                held.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // The SAME guard as the top of this method, asked again — because the latch above is where a
        // read waits across a teardown (MR review). `reset()` tears every static down and counts the
        // latch down LAST, so a read released by it wakes to find `instance` already null and adds
        // nothing. The top guard cannot see that: this read passed it before the latch existed.
        //
        // That ordering is load-bearing and was wrong until #232: the countdown came three statements
        // before `instance = null`, so the released read passed a guard armed against it.
        //
        // It matters more than the usual stale-counter tidiness: `awaitPastHold` is an ABSOLUTE count,
        // so one stale increment makes the next test's wait return immediately and re-opens the very
        // race this field was added to close.
        if (this != instance) {
            return empty();
        }
        // Past the latch: a latch armed from here on cannot catch this read (#229).
        PAST_HOLD.merge(dir, 1, Integer::sum);
        final int seen = REPORTED.get();
        LAST_SEEN.set(seen);
        final Iterator<Map.Entry<RecordKey, FieldMap>> rows = List.of(Map.entry(RecordKey.of(dir),
                FieldMap.builder().put("dir", dir).put("v", (long) seen).build())).iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return rows;
            }

            @Override
            public boolean truncated() {
                return false;
            }

            @Override
            public void close() {
            }
        };
    }

    /** Signal staleness for a scope, with the exact params this plugin was handed for it. */
    void signalStale(final String tableId, final String dir) {
        final FieldMap asHanded = HANDED.get(dir);
        ctx.invalidate(tableId, asHanded != null ? asHanded
                : FieldMap.builder().put("dir", dir).build());
    }

    /** Signal with params REBUILT rather than remembered — the silent-mismatch case. */
    void signalStaleRebuilt(final String tableId, final long dirAsNumber) {
        ctx.invalidate(tableId, FieldMap.builder().put("dir", dirAsNumber).build());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        instance = this;
    }

    /**
     * An answer that asserts NOTHING about the scope, for a read arriving after this instance retired.
     *
     * <p>Empty and {@code truncated() == false} would be a different claim: `SnapshotDiff` reads that
     * as "these are all the rows", and emits a delete for every key the scope holds. A retirement
     * answer has looked at nothing, and the ADR's first diff rule already names the form that says so
     * — a truncated snapshot never generates deletes. Nothing observes it today, which is precisely
     * the "harmless today" the guard above warns about.
     */
    private static SnapshotResult empty() {
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return List.<Map.Entry<RecordKey, FieldMap>>of().iterator();
            }

            @Override
            public boolean truncated() {
                return true;   // "I looked at nothing", not "the scope is empty"
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public void start() {
    }

    @Override
    public void stop() {
    }

    @Override
    public HealthStatus health() {
        return HealthStatus.up();
    }
}
