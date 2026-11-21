/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link SystemInfoPlugin} through the SPI against deterministic fake samplers and a manual
 * scheduler (each test runs sweeps synchronously) — delta computation, CPU% (process and per-core),
 * pid reuse, cap eviction, the bounded history streams, per-subscription health — all without OSHI
 * (demo-system-app.md §testing).
 *
 * <p>Time is injected, not measured: {@link #nanos} is the scheduler's notion of "now" and
 * {@link #wallMicros} the wall clock {@code start()} anchors {@code sampleTime} to once. History
 * tests therefore drive sweeps with {@link #tick} so a sweep's {@code sampleTime} — half of every
 * history row key, and the retention sweep's reference point — is exactly the elapsed test time.
 */
class SystemInfoPluginTest {

    private static final String PID_1 = "1";
    /** 1 Hz sweeps holding 3 seconds of history — small enough to walk the window in a test. */
    private static final Map<String, String> HISTORY_CONFIG =
            Map.of("sampleIntervalMs", "1000", "historyWindowMs", "3000");

    private final ManualScheduler scheduler = new ManualScheduler();
    private final CapturingListener listener = new CapturingListener();
    /** The injected monotonic clock; {@link #tick} advances it a sweep at a time. */
    private final AtomicLong nanos = new AtomicLong();
    /** The injected wall clock, read once at {@code start()} — 0 so a sampleTime IS elapsed micros. */
    private final AtomicLong wallMicros = new AtomicLong();

    // ---- threads (ADR-0035: the first PARAMETERISED and first PULL table) ----

    /**
     * The scope reaches the sampler — the assertion the whole of #184 exists to make true.
     *
     * <p>Not "the snapshot succeeded" and not "rows came back": that the plugin READ THE PARAM and
     * asked the OS about that process and no other.
     */
    @Test
    void aThreadsSnapshotTellsTheSamplerWhichProcess() {
        final ScriptedSampler sampler = new ScriptedSampler()
                .threads(List.of(List.of(thread(42, 1, "RUNNING", 500), thread(42, 2, "SLEEPING", 500))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());

        final List<Map.Entry<RecordKey, FieldMap>> rows = snapshotThreads(plugin, 42);

        assertEquals(42L, sampler.lastThreadPid, "the param must reach the sampler");
        assertEquals(List.of("42:1", "42:2"), rows.stream().map(r -> r.getKey().value()).toList());
    }

    @Test
    void aThreadsSnapshotAfterStopIsRefusedNotAnNpe() {
        final SystemInfoPlugin plugin = plugin(new ScriptedSampler(), Map.of());
        plugin.stop();

        final IllegalStateException e =
                assertThrows(IllegalStateException.class, () -> snapshotThreads(plugin, 42));
        assertEquals("system plugin is not started", e.getMessage());
    }

    /**
     * Rows carry `pid`, and the key is the PAIR.
     *
     * <p>Two processes can hold the same tid and every scope of this table shares one keyed store, so
     * a tid-only key would have one process's threads silently overwrite another's — the collision
     * ADR-0035 §3 requires every param to be a key column in order to prevent. The row carries `pid`
     * for the same reason: its scope has to be derivable from it.
     */
    @Test
    void threadRowsCarryTheirPidAndAreKeyedByThePair() {
        final ScriptedSampler sampler = new ScriptedSampler()
                .threads(List.of(List.of(thread(7, 1, "RUNNING", 500))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());

        final List<Map.Entry<RecordKey, FieldMap>> rows = snapshotThreads(plugin, 7);

        assertEquals("7:1", rows.get(0).getKey().value());
        assertEquals(7L, rows.get(0).getValue().getLong(SystemInfoPlugin.COL_PID));
    }

    /**
     * A snapshot of this table is NEVER truncated, and says so.
     *
     * <p>`truncated` is what tells the framework whether an absent row means "deleted" or "beyond the
     * cut" — so a source that got this wrong would either delete a live scope every refresh or never
     * delete anything. A process's threads are tens of rows, which is the whole reason `pid` is a
     * param rather than a filter.
     */
    @Test
    void aThreadsSnapshotIsNeverTruncated() {
        final ScriptedSampler sampler = new ScriptedSampler()
                .threads(List.of(List.of(thread(42, 1, "RUNNING", 500))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());

        try (SnapshotResult result = plugin.snapshot(threadsSpec(),
                SnapshotRequest.of(FieldMap.builder().int64(SystemInfoPlugin.PARAM_PID, 42).build(), 1000))) {
            assertFalse(result.truncated(), "a whole scope was returned, so absence means deleted");
        }
    }

    /**
     * A source with no pid has nothing to enumerate, so it refuses rather than defaulting.
     *
     * <p>Defaulting to "every process" would turn a missing value into the single most expensive read
     * this plugin can make — the outcome parameterisation exists to prevent.
     */
    @Test
    void aThreadsSnapshotWithoutAPidIsRefused() {
        final SystemInfoPlugin plugin = plugin(new ScriptedSampler(), Map.of());
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> plugin.snapshot(threadsSpec(), SnapshotRequest.of(10)));
        assertTrue(thrown.getMessage().contains("no 'all threads' to fall back to"),
                thrown.getMessage());
    }

    /**
     * The plugin holds NOTHING between snapshots — the claim the pull conversion is for.
     *
     * <p>It owned a timer, a map of what it had emitted and its own patch/delete diff; all of it is
     * the framework's now. Two identical snapshots returning identical rows is what "stateless" looks
     * like from outside: no suppression, no "unchanged" shortcut, no memory of the first.
     */
    @Test
    void aThreadsSnapshotKeepsNoStateBetweenReads() {
        final ScriptedSampler sampler = new ScriptedSampler().threads(List.of(
                List.of(thread(42, 1, "RUNNING", 500)),
                List.of(thread(42, 1, "RUNNING", 500))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());

        assertEquals(1, snapshotThreads(plugin, 42).size());
        assertEquals(1, snapshotThreads(plugin, 42).size(),
                "a second read returns the scope whole, because nothing was remembered from the first");
    }

    // ---- processes (slice 1) ----

    @Test
    void firstSweepSeedsFullRowsWithZeroCpu() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 100, 100, 1_000), sample(2, 0, 0, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();

        assertEquals(List.of("record:1", "record:2"), listener.events);
        final FieldMap row = listener.rows.get(PID_1);
        assertEquals(1L, row.getLong(SystemInfoPlugin.COL_PID));
        assertEquals("proc-1", row.getString(SystemInfoPlugin.COL_NAME));
        assertEquals(0.0, row.getDouble(SystemInfoPlugin.COL_CPU_PERCENT));
        // startTime carrier is epoch MICROseconds (the sampler reports ms).
        assertEquals(50_000_000L * 1000, row.getLong(SystemInfoPlugin.COL_START_TIME));
    }

    @Test
    void identifyingColumnsAreEMPTYUnlessTheDeploymentOptsIn() {
        // demo-system-app.md §Exposure: "the column set is minimized — no command lines, no paths, no
        // environment", because `processes` publishes to any entitled session and a command line
        // routinely carries secrets (a token passed as a flag is visible in argv to anything that can
        // read the process list). #180 slice 3 adds the columns for the detail panel and keeps that
        // posture as the DEFAULT — so this asserts the default, which is the half a feature's own
        // tests never cover.
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(detailed(1, 100, 100, 1_000, "/bin/proc --token=hunter2", 7))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();

        final FieldMap row = listener.rows.get(PID_1);
        assertEquals("", row.getString(SystemInfoPlugin.COL_COMMAND_LINE));
        assertEquals("", row.getString(SystemInfoPlugin.COL_PATH));
        assertEquals("", row.getString(SystemInfoPlugin.COL_WORKING_DIR));
        // EMPTY, not absent: a table's schema is its metadata's, so a column that came and went with
        // a config key would make the served schema disagree with the published document.
        assertTrue(row.has(SystemInfoPlugin.COL_COMMAND_LINE), "the column exists, redacted");
        // …and the columns that identify nothing are published either way.
        assertEquals(1L, row.getLong(SystemInfoPlugin.COL_PARENT_PID));
        assertEquals(7L, row.getLong(SystemInfoPlugin.COL_OPEN_FILES));
    }

    @Test
    void aRedactedFieldCannotESCAPETHROUGHAPATCHEITHER() {
        // The review's question, and a fair one: the default test above asserts the SEED. A field
        // suppressed on the way in but re-read on a later sweep would escape through the patch path
        // instead — a leak that the seed assertion cannot see, because by then the row is already on
        // screen and only the diff is on the wire.
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(detailed(1, 100, 100, 1_000, "/bin/proc --token=hunter2", 7)),
                // The command line CHANGES between sweeps, which is the only way a patch for it could
                // be generated at all — so if redaction were skipped, this is the sweep that shows it.
                List.of(detailed(1, 250, 250, 2_000, "/bin/proc --token=rotated", 9))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();
        listener.events.clear();
        scheduler.runOnce();

        // The moving column still patches — the panel must not show a stale open-file count…
        final FieldMap patch = listener.patches.get(PID_1);
        assertEquals(9L, patch.getLong(SystemInfoPlugin.COL_OPEN_FILES));
        // …and the suppressed one is not in the diff, because it never differed: both sweeps were
        // blanked at the boundary, so there is nothing to send and nothing to leak.
        assertFalse(patch.has(SystemInfoPlugin.COL_COMMAND_LINE), "argv must not escape via a patch");
        assertFalse(patch.has(SystemInfoPlugin.COL_PATH));
        assertFalse(patch.has(SystemInfoPlugin.COL_WORKING_DIR));
        // And the plugin ASKED the sampler not to read them — the half that keeps a secret off the
        // heap rather than merely off the wire.
        assertEquals(Boolean.FALSE, sampler.lastIncludeIdentifying);
    }

    @Test
    void detailColumnsSeedOnceAndPatchONLYWhenTheyMove() {
        // The whole argument for putting the detail fields on THIS table rather than a second one
        // (#180 slice 3): the plugin seeds full rows and then patches changed fields only, so a
        // command line — which never changes for the life of a pid — costs one seed and nothing
        // afterwards, while a second table would stream every process again to serve a panel that
        // shows one. If that ever stopped being true, the cheap choice would silently become the
        // expensive one, and nothing else in this suite would notice.
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(detailed(1, 100, 100, 1_000, "/bin/proc --serve", 7)),
                // Same command line, MORE open files: the moving column must patch, the static one
                // must not — and the counters are advanced so the sweep has something to send at all.
                List.of(detailed(1, 250, 250, 2_000, "/bin/proc --serve", 9))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of("includeProcessCommandLines", "true"));
        subscribeProcesses(plugin);

        scheduler.runOnce();
        final FieldMap seeded = listener.rows.get(PID_1);
        assertEquals("/bin/proc --serve", seeded.getString(SystemInfoPlugin.COL_COMMAND_LINE));
        assertEquals("/bin/proc-1", seeded.getString(SystemInfoPlugin.COL_PATH));
        assertEquals(1L, seeded.getLong(SystemInfoPlugin.COL_PARENT_PID));
        assertEquals(7L, seeded.getLong(SystemInfoPlugin.COL_OPEN_FILES));

        listener.events.clear();
        scheduler.runOnce();
        // The PATCH map, not the row map: a row is a full record, and asserting a column's absence
        // from a full record would be asserting the wrong thing entirely.
        final FieldMap patch = listener.patches.get(PID_1);
        assertEquals(9L, patch.getLong(SystemInfoPlugin.COL_OPEN_FILES), "openFiles moved");
        // The static columns are ABSENT from the patch — not present-and-equal. A patch carrying an
        // unchanged command line every second is the cost this design claims not to pay.
        assertFalse(patch.has(SystemInfoPlugin.COL_COMMAND_LINE), "commandLine must not re-send");
        assertFalse(patch.has(SystemInfoPlugin.COL_PATH), "path must not re-send");
        assertFalse(patch.has(SystemInfoPlugin.COL_WORKING_DIR), "workingDirectory must not re-send");
    }

    @Test
    void secondSweepComputesCpuFromCounterDeltasAndPatchesOnlyChanges() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 100, 100, 1_000)),
                // +150ms kernel, +150ms user over +1000ms uptime → 30%.
                List.of(sample(1, 250, 250, 2_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(List.of("record:1", "patch:1"), listener.events);
        final FieldMap patch = listener.patches.get(PID_1);
        assertEquals(30.0, patch.getDouble(SystemInfoPlugin.COL_CPU_PERCENT));
        // Unchanged fields are not re-sent in the patch.
        assertEquals(1, patch.size());
    }

    /**
     * Every diffed column that moves is patched with its new value, in the plugin's column order, and
     * nothing else is: the identity (pid, start time) is the same process's. Mutation: drop any one
     * column's diff → that column is missing from the patch.
     */
    @Test
    void everyColumnThatMovesIsPatchedInColumnOrder() {
        final ProcessSample before = new ProcessSample(1, "proc", "alice", "RUNNING", 100, 100, 1_000,
                1_024, 2, 50_000_000, "/bin/proc --a", "/bin/proc", "/tmp", 1, 20, 4_096, 7);
        final ProcessSample after = new ProcessSample(1, "proc2", "bob", "SLEEPING", 250, 250, 2_000,
                2_048, 3, 50_000_000, "/bin/proc --b", "/usr/bin/proc", "/var", 9, 10, 8_192, 8);
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(List.of(before), List.of(after)));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of("includeProcessCommandLines", "true"));
        subscribeProcesses(plugin);

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(List.of("record:1", "patch:1"), listener.events);
        final FieldMap patch = listener.patches.get(PID_1);
        assertEquals(List.of(SystemInfoPlugin.COL_NAME, SystemInfoPlugin.COL_USER, SystemInfoPlugin.COL_STATE,
                SystemInfoPlugin.COL_CPU_PERCENT, SystemInfoPlugin.COL_RSS_BYTES, SystemInfoPlugin.COL_THREAD_COUNT,
                SystemInfoPlugin.COL_COMMAND_LINE, SystemInfoPlugin.COL_PATH, SystemInfoPlugin.COL_WORKING_DIR,
                SystemInfoPlugin.COL_PARENT_PID, SystemInfoPlugin.COL_PRIORITY, SystemInfoPlugin.COL_VIRTUAL_BYTES,
                SystemInfoPlugin.COL_OPEN_FILES), List.copyOf(patch.columns()));
        assertEquals("proc2", patch.getString(SystemInfoPlugin.COL_NAME));
        assertEquals("bob", patch.getString(SystemInfoPlugin.COL_USER));
        assertEquals("SLEEPING", patch.getString(SystemInfoPlugin.COL_STATE));
        assertEquals(30.0, patch.getDouble(SystemInfoPlugin.COL_CPU_PERCENT));
        assertEquals(2_048L, patch.getLong(SystemInfoPlugin.COL_RSS_BYTES));
        assertEquals(3L, patch.getLong(SystemInfoPlugin.COL_THREAD_COUNT));
        assertEquals("/bin/proc --b", patch.getString(SystemInfoPlugin.COL_COMMAND_LINE));
        assertEquals("/usr/bin/proc", patch.getString(SystemInfoPlugin.COL_PATH));
        assertEquals("/var", patch.getString(SystemInfoPlugin.COL_WORKING_DIR));
        assertEquals(9L, patch.getLong(SystemInfoPlugin.COL_PARENT_PID));
        assertEquals(10L, patch.getLong(SystemInfoPlugin.COL_PRIORITY));
        assertEquals(8_192L, patch.getLong(SystemInfoPlugin.COL_VIRTUAL_BYTES));
        assertEquals(8L, patch.getLong(SystemInfoPlugin.COL_OPEN_FILES));
    }

    @Test
    void identicalSweepEmitsNothing() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 100, 100, 1_000)),
                // Same counters, advanced uptime → cpu stays 0 → no patch at all.
                List.of(sample(1, 100, 100, 2_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(List.of("record:1"), listener.events);
    }

    @Test
    void nonPositiveUptimeDeltaYieldsZeroCpuNotNaN() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 100, 100, 1_000)),
                // Uptime did not advance; busy counters did. Guard: cpu = 0, never NaN/Infinity.
                List.of(sample(1, 900, 900, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();
        scheduler.runOnce();

        // cpu 0 → unchanged from seed; no cpu patch is emitted.
        assertEquals(List.of("record:1"), listener.events);
    }

    @Test
    void exitedPidIsDeletedAndNewPidIsRecorded() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 100, 100, 1_000), sample(2, 0, 0, 1_000)),
                List.of(sample(1, 100, 100, 2_000), sample(3, 0, 0, 500))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(List.of("record:1", "record:2", "delete:2", "record:3"), listener.events);
    }

    @Test
    void recycledPidIsDeleteThenFreshRecordWithResetCpu() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 100, 100, 1_000)),
                // Same pid, different startTime: a different process — never a patch, cpu resets to 0.
                List.of(new ProcessSample(1, "proc-1b", "u", "RUNNING", 999, 999, 999, 42, 1,
                        60_000_000, "", "", "", 0, 0, 0, -1))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(List.of("record:1", "delete:1", "record:1"), listener.events);
        assertEquals(0.0, listener.rows.get(PID_1).getDouble(SystemInfoPlugin.COL_CPU_PERCENT));
        assertEquals("proc-1b", listener.rows.get(PID_1).getString(SystemInfoPlugin.COL_NAME));
    }

    @Test
    void capSeedsUncappedThenKeepsTopNByCpuWithEvictionDeletes() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 0, 0, 1_000), sample(2, 0, 0, 1_000), sample(3, 0, 0, 1_000)),
                // cpu: pid1 → 80%, pid2 → 40%, pid3 → 0% (limit 2 keeps 1 and 2, deletes 3).
                List.of(sample(1, 400, 400, 2_000), sample(2, 200, 200, 2_000), sample(3, 0, 0, 2_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of("processLimit", "2"));
        subscribeProcesses(plugin);

        scheduler.runOnce();
        assertEquals(3, listener.rows.size());    // first sweep is uncapped by design

        scheduler.runOnce();
        assertTrue(listener.events.contains("delete:3"), "the below-cap pid is evicted with a delete");
        assertEquals(List.of("record:1", "record:2", "record:3", "delete:3", "patch:1", "patch:2"),
                listener.events);
    }

    @Test
    void evictionIsNotStickyAHeatedUpPidReentersTheCap() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 0, 0, 1_000), sample(2, 0, 0, 1_000), sample(3, 0, 0, 1_000)),
                // Sweep 2: pid1 80%, pid2 40%, pid3 0% → cap 2 keeps {1,2}, evicts 3.
                List.of(sample(1, 400, 400, 2_000), sample(2, 200, 200, 2_000), sample(3, 0, 0, 2_000)),
                // Sweep 3: pid3 goes to 100% while pid1/pid2 idle → cpu: pid1 0%, pid2 0%,
                // pid3 (Δ500+Δ500)/Δ1000 = 100% → kept = {3, 1} (tie on 0% → pid asc).
                List.of(sample(1, 400, 400, 3_000), sample(2, 200, 200, 3_000), sample(3, 500, 500, 3_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of("processLimit", "2"));
        subscribeProcesses(plugin);

        scheduler.runOnce();
        scheduler.runOnce();
        listener.events.clear();
        scheduler.runOnce();

        // The evicted pid's counters kept advancing, so its 100% ranks it back in: pid2 falls out
        // (delete), pid3 re-enters as a fresh full row with the CPU that earned re-entry.
        assertEquals(List.of("delete:2", "record:3", "patch:1"), listener.events);
        assertEquals(100.0, listener.rows.get("3").getDouble(SystemInfoPlugin.COL_CPU_PERCENT));
    }

    @Test
    void listenerFailureLeavesStateRetriedNextSweep() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 0, 0, 1_000)),
                List.of(sample(1, 0, 0, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        listener.throwOnNextRecord = true;
        subscribeProcesses(plugin);

        assertThrows(IllegalStateException.class, scheduler::runOnce,
                "the listener failure escapes to the (containing) scheduler");
        scheduler.runOnce();
        assertEquals(List.of("record:1"), listener.events, "the un-tracked row is re-seeded next sweep");
    }

    // ---- cpu-history (slice 4, #136) ----

    @Test
    void cpuHistoryWritesOneRowPerCorePerSweepAndNeverPatches() {
        final ScriptedSampler sampler = new ScriptedSampler().cpu(List.of(
                List.of(new CpuSample("total", 100, 1_000), new CpuSample("cpu0", 50, 500)),
                // Δbusy 300 / Δtotal 1000 → 30%; cpu0: Δ450/Δ500 → 90%.
                List.of(new CpuSample("total", 400, 2_000), new CpuSample("cpu0", 500, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, HISTORY_CONFIG);
        subscribeCpuHistory(plugin);

        tick(0);
        // The (re)subscribe reset comes first: history covers only this subscription's tenure.
        assertEquals(List.of("clear", "record:total@0", "record:cpu0@0"), listener.events);
        assertEquals(0.0, listener.rows.get("total@0").getDouble(SystemInfoPlugin.COL_PERCENT),
                "first sight still reads 0 — the derived dial's awaiting → first-value is unchanged");
        assertEquals(0L, listener.rows.get("total@0").getLong(SystemInfoPlugin.COL_SAMPLE_TIME));
        assertEquals("total@0", listener.rows.get("total@0").getString(SystemInfoPlugin.COL_SAMPLE_ID));
        assertEquals("total", listener.rows.get("total@0").getString(SystemInfoPlugin.COL_CORE),
                "the group-by column the derived `cpu` re-keys on");

        tick(1_000);
        // A SECOND row per core, not a patch: history is rows (conflation would collapse patches).
        assertEquals(List.of("clear", "record:total@0", "record:cpu0@0",
                "record:total@1000000", "record:cpu0@1000000"), listener.events);
        assertEquals(30.0, listener.rows.get("total@1000000").getDouble(SystemInfoPlugin.COL_PERCENT));
        assertEquals(90.0, listener.rows.get("cpu0@1000000").getDouble(SystemInfoPlugin.COL_PERCENT));
        assertEquals(1_000_000L,
                listener.rows.get("total@1000000").getLong(SystemInfoPlugin.COL_SAMPLE_TIME));
    }

    @Test
    void retentionDeletesTheRowThatFallsOutAtTheWindowBoundary() {
        final SystemInfoPlugin plugin = plugin(repeatingCpu(), HISTORY_CONFIG);   // window 3s @ 1s
        subscribeCpuHistory(plugin);

        tick(0);
        tick(1_000);
        tick(2_000);
        listener.events.clear();
        // Exactly 3s old is still IN the window — the edge is exclusive (see expire()).
        tick(3_000);
        assertEquals(List.of("record:total@3000000"), listener.events,
                "the boundary sample is the window's last member, not the first one out");

        listener.events.clear();
        tick(4_000);
        assertEquals(List.of("delete:total@0", "record:total@4000000"), listener.events,
                "one sweep later it is strictly older than the window, and goes");

        listener.events.clear();
        tick(5_000);
        assertEquals(List.of("delete:total@1000000", "record:total@5000000"), listener.events,
                "and one row leaves per sweep thereafter — the window holds steady");
    }

    @Test
    void retentionRunsUnconditionallySoAThrowingSamplerStillAgesItsGroupOut() {
        final Deque<List<CpuSample>> sweeps =
                new ArrayDeque<>(List.of(List.of(new CpuSample("total", 100, 1_000))));
        final ScriptedSampler sampler = new ScriptedSampler() {
            @Override
            public List<ThreadSample> threads(final long pid) {
                return List.of();
            }

            @Override
            public List<CpuSample> cpu() {
                if (sweeps.isEmpty()) {
                    throw new IllegalStateException("cpu sampling failed");
                }
                return sweeps.pop();
            }
        };
        final SystemInfoPlugin plugin = plugin(sampler, HISTORY_CONFIG);
        subscribeCpuHistory(plugin);

        tick(0);
        listener.events.clear();
        tick(1_000);   // the sampler throws from here on: no rows, but the sweep still runs
        tick(2_000);
        tick(3_000);
        assertEquals(List.of(), listener.events, "nothing is past the window's edge yet");

        tick(4_000);
        assertEquals(List.of("delete:total@0"), listener.events,
                "a promise of at most historyWindowMs must not be suspended by a sampler fault — the "
                        + "group drains and the derived dial returns to awaiting");
        assertEquals(HealthStatus.State.DEGRADED, plugin.health().state());
    }

    @Test
    void aVanishedCoreTakesItsHistoryWithIt() {
        final ScriptedSampler sampler = new ScriptedSampler().cpu(List.of(
                List.of(new CpuSample("total", 100, 1_000), new CpuSample("cpu0", 50, 500)),
                // total's ticks did not advance (Δtotal 0 → 0%); cpu0 vanished (virtualized hosts).
                List.of(new CpuSample("total", 900, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, HISTORY_CONFIG);
        subscribeCpuHistory(plugin);

        tick(0);
        listener.events.clear();
        tick(1_000);

        // Not merely "stop sampling it": an aggregate deletes a group only when its LAST member
        // leaves, so the derived row would otherwise linger a whole window at a frozen reading.
        assertEquals(List.of("record:total@1000000", "delete:cpu0@0"), listener.events);
        assertEquals(0.0, listener.rows.get("total@1000000").getDouble(SystemInfoPlugin.COL_PERCENT));
    }

    @Test
    void anEmptySampleListIsEveryKeyVanishing() {
        final ScriptedSampler sampler = new ScriptedSampler().cpu(List.of(
                List.of(new CpuSample("total", 100, 1_000)), List.of()));
        final SystemInfoPlugin plugin = plugin(sampler, HISTORY_CONFIG);
        subscribeCpuHistory(plugin);

        tick(0);
        listener.events.clear();
        tick(1_000);

        assertEquals(List.of("delete:total@0"), listener.events,
                "an empty sweep removes those rows at once — the other stall shape, and a different one");
    }

    @Test
    void aRowIsFiledForRetentionEvenWhenItsOwnDeliveryFails() {
        final SystemInfoPlugin plugin = plugin(repeatingCpu(), HISTORY_CONFIG);
        subscribeCpuHistory(plugin);
        listener.throwOnNextRecord = true;

        // The record never lands, but the ledger was written FIRST (unlike the processes stream's
        // advance-on-success): a row that may be half-delivered must stay reachable by retention.
        assertThrows(IllegalStateException.class, () -> tick(0));
        assertEquals(List.of("clear"), listener.events);

        tick(4_000);
        assertEquals(List.of("clear", "delete:total@0", "record:total@4000000"), listener.events,
                "an unfiled row would leak into the materialized table and the aggregate's index "
                        + "forever — a delete of a key that never landed is a downstream no-op");
    }

    @Test
    void aFailedRetentionDeleteIsRetriedOnTheNextSweepNotDropped() {
        final SystemInfoPlugin plugin = plugin(repeatingCpu(), HISTORY_CONFIG);
        subscribeCpuHistory(plugin);

        tick(0);
        listener.throwOnNextDelete = true;
        // The row is un-filed only AFTER its delete lands, so a throwing listener leaves it filed.
        assertThrows(IllegalStateException.class, () -> tick(4_000));

        listener.events.clear();
        tick(5_000);
        assertEquals(List.of("delete:total@0", "record:total@5000000"), listener.events,
                "the eviction is retried rather than lost — otherwise the window silently grows");
    }

    @Test
    void sampleTimeIsMonotonicAcrossABackwardsWallClockStep() {
        wallMicros.set(5_000_000L);
        final SystemInfoPlugin plugin = plugin(repeatingCpu(), HISTORY_CONFIG);
        subscribeCpuHistory(plugin);

        tick(0);
        // An NTP step moves the wall clock a minute BACKWARDS mid-tenure. sampleTime is half the row
        // key and the `by` of the derived `last`, so a repeat would overwrite a distinct sample and
        // pin the dial to a future one — it must not follow the wall clock at all after start().
        wallMicros.set(5_000_000L - 60_000_000L);
        tick(1_000);
        tick(2_000);

        assertEquals(List.of("clear", "record:total@5000000", "record:total@6000000",
                "record:total@7000000"), listener.events);
    }

    // ---- memory-history (slice 4, #136) ----

    @Test
    void memoryHistoryWritesOneRowPerPoolPerSweep() {
        final ScriptedSampler sampler = new ScriptedSampler().memory(List.of(
                List.of(new MemorySample("physical", 1_000, 400), new MemorySample("swap", 500, 500)),
                List.of(new MemorySample("physical", 1_000, 300), new MemorySample("swap", 600, 500))));
        final SystemInfoPlugin plugin = plugin(sampler, HISTORY_CONFIG);
        subscribeMemoryHistory(plugin);

        tick(0);
        assertEquals(List.of("clear", "record:physical@0", "record:swap@0"), listener.events);
        assertEquals(600L, listener.rows.get("physical@0").getLong(SystemInfoPlugin.COL_USED_BYTES));
        assertEquals("physical", listener.rows.get("physical@0").getString(SystemInfoPlugin.COL_ID),
                "the POOL name survives under `id` — the client's seriesKey and gauge filter read it");

        tick(1_000);
        final FieldMap physical = listener.rows.get("physical@1000000");
        assertEquals(700L, physical.getLong(SystemInfoPlugin.COL_USED_BYTES));
        assertEquals(70.0, physical.getDouble(SystemInfoPlugin.COL_USED_PERCENT), "used/total × 100 (#123)");
        assertEquals(7, physical.size(), "a full row every sweep — history is never patched");
        assertEquals(600L, listener.rows.get("swap@1000000").getLong(SystemInfoPlugin.COL_TOTAL_BYTES));
    }

    @Test
    void zeroCapacityPoolReadsZeroPercentNeverNaN() {
        final ScriptedSampler sampler = new ScriptedSampler().memory(List.of(
                List.of(new MemorySample("swap", 0, 0))));
        final SystemInfoPlugin plugin = plugin(sampler, HISTORY_CONFIG);
        subscribeMemoryHistory(plugin);

        tick(0);

        assertEquals(0.0, listener.rows.get("swap@0").getDouble(SystemInfoPlugin.COL_USED_PERCENT),
                "swapless hosts read 0%, never NaN (the cpu degenerate-case rule)");
    }

    @Test
    void aVanishedMemoryPoolTakesItsHistoryWithIt() {
        final ScriptedSampler sampler = new ScriptedSampler().memory(List.of(
                List.of(new MemorySample("physical", 1_000, 400), new MemorySample("swap", 500, 500)),
                // Swap vanished (seam contract, not observed with OSHI today).
                List.of(new MemorySample("physical", 1_000, 400))));
        final SystemInfoPlugin plugin = plugin(sampler, HISTORY_CONFIG);
        subscribeMemoryHistory(plugin);

        tick(0);
        listener.events.clear();
        tick(1_000);

        assertEquals(List.of("record:physical@1000000", "delete:swap@0"), listener.events,
                "the pool's history goes too — same rule as a vanished core, so its group empties");
    }

    @Test
    void historyWindowBelowTheSampleIntervalIsFlooredAtOneSweep() {
        // A window shorter than a sweep would age every sample out the tick after it landed,
        // leaving the derived current-value tables permanently empty.
        final SystemInfoPlugin plugin = plugin(repeatingCpu(),
                Map.of("sampleIntervalMs", "1000", "historyWindowMs", "10"));
        subscribeCpuHistory(plugin);

        tick(0);
        listener.events.clear();
        tick(1_000);
        assertEquals(List.of("record:total@1000000"), listener.events,
                "floored at the interval, so the group is never momentarily empty");

        listener.events.clear();
        tick(2_000);
        assertEquals(List.of("delete:total@0", "record:total@2000000"), listener.events,
                "and it still holds only the window: one sample in, one out");
    }

    // ---- health (per-subscription, slice 2) ----

    @Test
    void samplerFailuresDegradeHealthAfterThreeAndRecoverOnSuccess() {
        final Deque<List<ProcessSample>> sweeps = new ArrayDeque<>();
        sweeps.add(List.of(sample(1, 0, 0, 1_000)));
        final ScriptedSampler sampler = new ScriptedSampler() {
            @Override
            public List<ThreadSample> threads(final long pid) {
                return List.of();
            }

            @Override
            public List<ProcessSample> processes(final boolean includeIdentifying) {
                if (sweeps.isEmpty()) {
                    throw new IllegalStateException("sweep failed");
                }
                return sweeps.pop();
            }
        };
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);

        scheduler.runOnce();
        assertEquals(HealthStatus.State.UP, plugin.health().state());
        scheduler.runOnce();
        scheduler.runOnce();
        assertEquals(HealthStatus.State.UP, plugin.health().state(), "one or two failures stay UP");
        scheduler.runOnce();
        assertEquals(HealthStatus.State.DEGRADED, plugin.health().state(), "third consecutive failure degrades");

        sweeps.add(List.of(sample(1, 0, 0, 2_000)));
        scheduler.runOnce();
        assertEquals(HealthStatus.State.UP, plugin.health().state(), "a good sweep recovers");
    }

    @Test
    void oneTablesHealthySweepDoesNotResetAnothersFailureStreak() {
        final ScriptedSampler sampler =
                new ScriptedSampler().processes(List.of(List.of(sample(1, 0, 0, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        subscribeProcesses(plugin);
        subscribeCpuHistory(plugin);

        // The cpu domain is unscripted → its sampler call throws every sweep, while the processes
        // sweep stays healthy. Per-subscription streaks: three runs degrade the plugin's folded
        // health even though the processes subscription succeeds every time.
        scheduler.runOnce();
        scheduler.runOnce();
        assertEquals(HealthStatus.State.UP, plugin.health().state());
        scheduler.runOnce();
        assertEquals(HealthStatus.State.DEGRADED, plugin.health().state(),
                "the healthy processes sweep must not reset the cpu streak");
    }

    @Test
    void sweepOverrunDegradesHealthAndRecoversInBudget() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 0, 0, 1_000)),
                List.of(sample(1, 0, 0, 2_000)),
                List.of(sample(1, 0, 0, 3_000))));
        // Nano clock, one read for start()'s sampleTime anchor and then start/end per sweep: sweep 1
        // takes 150ms (> 100ms interval), sweeps 2 and 3 take 1ms.
        final Deque<Long> scriptedNanos = new ArrayDeque<>(List.of(
                0L, 0L, 150_000_000L, 200_000_000L, 201_000_000L, 300_000_000L, 301_000_000L));
        final SystemInfoPlugin plugin =
                new SystemInfoPlugin(() -> sampler, scriptedNanos::pop, () -> 0L);
        plugin.init(new SimplePluginContext("test", Map.of("sampleIntervalMs", "100"), scheduler));
        plugin.start();
        subscribeProcesses(plugin);

        scheduler.runOnce();
        assertEquals(HealthStatus.State.DEGRADED, plugin.health().state(), "an overrunning sweep degrades");
        scheduler.runOnce();
        assertEquals(HealthStatus.State.UP, plugin.health().state(), "an in-budget sweep recovers");
    }

    // ---- lifecycle / descriptor ----

    @Test
    void closeStopsDeliveryAndStopClosesSubscriptions() {
        final ScriptedSampler sampler = new ScriptedSampler().processes(List.of(
                List.of(sample(1, 0, 0, 1_000)), List.of(sample(1, 500, 500, 2_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        final Subscription subscription = subscribeProcesses(plugin);

        scheduler.runOnce();
        subscription.close();
        scheduler.runOnce();
        assertEquals(List.of("record:1"), listener.events, "no delivery after close");
        assertTrue(scheduler.lastHandle.isCancelled(), "close cancels the sweep task");

        plugin.stop();
        assertEquals(HealthStatus.State.DOWN, plugin.health().state());
    }

    @Test
    void subscribingAnUnknownTableThrows() {
        final SystemInfoPlugin plugin = plugin(new ScriptedSampler(), Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> plugin.subscribe(table("disks", "id"), listener));
    }

    @Test
    void descriptorDeclaresSubscribeOnlyAndConfigClampsInterval() {
        final SystemInfoPlugin plugin = plugin(new ScriptedSampler(), Map.of("sampleIntervalMs", "5"));
        assertEquals("soliscode.system", plugin.descriptor().pluginId());
        subscribeProcesses(plugin);
        assertEquals(Duration.ofMillis(100), scheduler.lastPeriod, "interval clamps to the 100ms floor");
        assertEquals(Set.of(Capability.SUBSCRIBE, Capability.SNAPSHOT, Capability.COMMAND),
                plugin.descriptor().capabilities());
    }

    // ---- harness ----

    private SystemInfoPlugin plugin(final SystemSampler sampler, final Map<String, String> config) {
        final SystemInfoPlugin plugin =
                new SystemInfoPlugin(() -> sampler, nanos::get, wallMicros::get);
        plugin.init(new SimplePluginContext("test", config, scheduler));
        plugin.start();
        return plugin;
    }

    /** Run one sweep as if it fired {@code atMs} after {@code start()} — its sampleTime follows. */
    private void tick(final long atMs) {
        nanos.set(atMs * 1_000_000L);
        scheduler.runOnce();
    }

    private static TableSpec threadsSpec() {
        return new TableSpec(SystemInfoPlugin.THREADS_TABLE,
                List.of(SystemInfoPlugin.COL_PID, SystemInfoPlugin.COL_TID),
                TableSpec.of(SystemInfoPlugin.THREADS_TABLE,
                        List.of(SystemInfoPlugin.COL_PID, SystemInfoPlugin.COL_TID)).schema(),
                Map.of(), List.of(TableSpec.Param.of(SystemInfoPlugin.PARAM_PID)),
                TableSpec.Feed.polled(java.time.Duration.ofSeconds(1)));
    }

    /** One whole scope, read out. The plugin holds nothing, so there is nothing else to inspect. */
    private static List<Map.Entry<RecordKey, FieldMap>> snapshotThreads(final SystemInfoPlugin plugin,
            final long pid) {
        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        try (SnapshotResult result = plugin.snapshot(threadsSpec(), SnapshotRequest.of(
                FieldMap.builder().int64(SystemInfoPlugin.PARAM_PID, pid).build(), 1000))) {
            result.rows().forEachRemaining(rows::add);
        }
        return rows;
    }

    private static ThreadSample thread(final long pid, final long tid, final String state,
            final long startMs) {
        return new ThreadSample(pid, tid, "t-" + tid, state, 5, 10, 20, 1_000, startMs);
    }

    private Subscription subscribeProcesses(final SystemInfoPlugin plugin) {
        return plugin.subscribe(table(SystemInfoPlugin.PROCESSES_TABLE, SystemInfoPlugin.COL_PID), listener);
    }

    private void subscribeCpuHistory(final SystemInfoPlugin plugin) {
        plugin.subscribe(table(SystemInfoPlugin.CPU_HISTORY_TABLE, SystemInfoPlugin.COL_SAMPLE_ID), listener);
    }

    private void subscribeMemoryHistory(final SystemInfoPlugin plugin) {
        plugin.subscribe(table(SystemInfoPlugin.MEMORY_HISTORY_TABLE, SystemInfoPlugin.COL_SAMPLE_ID),
                listener);
    }

    /** A cpu sampler that reports one idle {@code total} core forever (the retention fixtures). */
    private static ScriptedSampler repeatingCpu() {
        return new ScriptedSampler().cpu(List.of(List.of(new CpuSample("total", 100, 1_000))));
    }

    private static TableSpec table(final String tableId, final String keyColumn) {
        return TableSpec.of(tableId, List.of(keyColumn));
    }

    /** A live process: busy/uptime counters in ms, fixed name/user/state, startTime 50_000_000ms. */
    private static ProcessSample sample(final long pid, final long kernelMs, final long userMs,
            final long upMs) {
        return detailed(pid, kernelMs, userMs, upMs, "/bin/proc-" + pid + " --run", 7);
    }

    /**
     * The same process with its DETAIL fields set (#180 slice 3), so a test can vary a static column
     * (the command line) or a moving one (open files) independently of the counters.
     */
    private static ProcessSample detailed(final long pid, final long kernelMs, final long userMs,
            final long upMs, final String commandLine, final long openFiles) {
        return new ProcessSample(pid, "proc-" + pid, "user", "RUNNING", kernelMs, userMs, upMs,
                1024 * pid, 2, 50_000_000, commandLine, "/bin/proc-" + pid, "/tmp",
                1, 20, 4096 * pid, openFiles);
    }

    /**
     * Scripted per domain: each sweep list is returned once, then the last repeats; an unscripted
     * domain throws (which doubles as the "failing sampler" fixture for health tests).
     */
    private static class ScriptedSampler implements SystemSampler {

        /** What the plugin last ASKED for, so a test can assert the flag reaches the sampler. */
        Boolean lastIncludeIdentifying;
        /** Which pid the plugin ASKED for — the assertion that the scope reached the sampler. */
        Long lastThreadPid;

        private final Deque<List<ProcessSample>> processSweeps = new ArrayDeque<>();
        private final Deque<List<CpuSample>> cpuSweeps = new ArrayDeque<>();
        private final Deque<List<MemorySample>> memorySweeps = new ArrayDeque<>();
        private final Deque<List<ThreadSample>> threadSweeps = new ArrayDeque<>();
        private List<ProcessSample> lastProcesses;
        private List<CpuSample> lastCpu;
        private List<MemorySample> lastMemory;

        ScriptedSampler processes(final List<List<ProcessSample>> scripted) {
            processSweeps.addAll(scripted);
            return this;
        }

        ScriptedSampler cpu(final List<List<CpuSample>> scripted) {
            cpuSweeps.addAll(scripted);
            return this;
        }

        ScriptedSampler threads(final List<List<ThreadSample>> scripted) {
            threadSweeps.addAll(scripted);
            return this;
        }

        ScriptedSampler memory(final List<List<MemorySample>> scripted) {
            memorySweeps.addAll(scripted);
            return this;
        }

        @Override
        public List<ProcessSample> processes(final boolean includeIdentifying) {
            lastIncludeIdentifying = includeIdentifying;
            if (!processSweeps.isEmpty()) {
                lastProcesses = processSweeps.pop();
            }
            if (lastProcesses == null) {
                throw new IllegalStateException("processes unscripted");
            }
            return lastProcesses;
        }

        @Override
        public List<ThreadSample> threads(final long pid) {
            lastThreadPid = pid;
            return threadSweeps.isEmpty() ? List.of() : threadSweeps.pop();
        }

        @Override
        public List<CpuSample> cpu() {
            if (!cpuSweeps.isEmpty()) {
                lastCpu = cpuSweeps.pop();
            }
            if (lastCpu == null) {
                throw new IllegalStateException("cpu unscripted");
            }
            return lastCpu;
        }

        @Override
        public List<MemorySample> memory() {
            if (!memorySweeps.isEmpty()) {
                lastMemory = memorySweeps.pop();
            }
            if (lastMemory == null) {
                throw new IllegalStateException("memory unscripted");
            }
            return lastMemory;
        }
    }

    /** Captures deliveries in order as {@code kind:key} plus the last row/patch per key. */
    private static final class CapturingListener implements SubscriptionListener {

        final List<String> events = new ArrayList<>();
        final Map<String, FieldMap> rows = new HashMap<>();
        final Map<String, FieldMap> patches = new HashMap<>();
        private boolean throwOnNextRecord;
        private boolean throwOnNextDelete;

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            if (throwOnNextRecord) {
                throwOnNextRecord = false;
                throw new IllegalStateException("listener failure");
            }
            events.add("record:" + key.value());
            rows.put(key.value(), fields);
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            events.add("patch:" + key.value());
            patches.put(key.value(), changed);
        }

        @Override
        public void onDelete(final RecordKey key) {
            if (throwOnNextDelete) {
                throwOnNextDelete = false;
                throw new IllegalStateException("listener failure");
            }
            events.add("delete:" + key.value());
        }

        @Override
        public void onClear() {
            events.add("clear");
        }
    }

    /** Captures scheduled tasks; tests run sweeps synchronously via {@link #runOnce()}. */
    private static final class ManualScheduler implements Scheduler {

        private final List<Runnable> tasks = new ArrayList<>();
        private Duration lastPeriod;
        private Handle lastHandle;

        void runOnce() {
            for (final Runnable task : List.copyOf(tasks)) {
                task.run();
            }
        }

        @Override
        public void execute(final Runnable task) {
            task.run();
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            return register(task);
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            this.lastPeriod = period;
            return register(task);
        }

        private ScheduledHandle register(final Runnable task) {
            tasks.add(task);
            lastHandle = new Handle();
            return lastHandle;
        }

        private static final class Handle implements ScheduledHandle {

            private volatile boolean cancelled;

            @Override
            public void cancel() {
                cancelled = true;
            }

            @Override
            public boolean isCancelled() {
                return cancelled;
            }
        }
    }

    /**
     * A pid that is not a whole number is refused, not truncated.
     *
     * <p>`Number.longValue()` truncates: 42.9 becomes pid 42 — a real process, and not the one anyone
     * named — and a range check after that truncation checks a value nobody sent. The server coerces
     * against the declared type before this is ever reached; the plugin checks again because a plugin
     * cannot assume its caller validated anything, and the identical defect was found in the server's
     * own coercion one slice earlier.
     */
    @Test
    void aNonIntegralPidIsRefusedRatherThanTruncated() {
        final SystemInfoPlugin plugin = plugin(new ScriptedSampler(), Map.of());
        for (final Object bad : List.of(42.9d, -0.5d, Double.NaN)) {
            assertThrows(IllegalArgumentException.class,
                    () -> plugin.snapshot(threadsSpec(), SnapshotRequest.of(
                            FieldMap.builder().put(SystemInfoPlugin.PARAM_PID, bad).build(), 1000)),
                    "a pid of " + bad + " names no process");
        }
    }
}
