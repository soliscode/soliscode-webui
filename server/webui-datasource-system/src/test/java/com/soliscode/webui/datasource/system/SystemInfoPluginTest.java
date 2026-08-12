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
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link SystemInfoPlugin} through the SPI against deterministic fake samplers and a manual
 * scheduler (each test runs sweeps synchronously) — delta computation, CPU% (process and per-core),
 * pid reuse, cap eviction, memory usage streams, per-subscription health — all without OSHI
 * (demo-system-app.md §testing).
 */
class SystemInfoPluginTest {

    private static final String PID_1 = "1";

    private final ManualScheduler scheduler = new ManualScheduler();
    private final CapturingListener listener = new CapturingListener();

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
                List.of(new ProcessSample(1, "proc-1b", "u", "RUNNING", 999, 999, 999, 42, 1, 60_000_000))));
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

    // ---- cpu (slice 2) ----

    @Test
    void cpuSeedsPerCoreRowsThenPatchesPercentAndSampleTimeEverySweep() {
        final ScriptedSampler sampler = new ScriptedSampler().cpu(List.of(
                List.of(new CpuSample("total", 100, 1_000), new CpuSample("cpu0", 50, 500)),
                // Δbusy 300 / Δtotal 1000 → 30%; cpu0: Δ450/Δ500 → 90%.
                List.of(new CpuSample("total", 400, 2_000), new CpuSample("cpu0", 500, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        plugin.subscribe(table(SystemInfoPlugin.CPU_TABLE, SystemInfoPlugin.COL_CORE), listener);

        scheduler.runOnce();
        assertEquals(List.of("record:total", "record:cpu0"), listener.events);
        assertEquals(0.0, listener.rows.get("total").getDouble(SystemInfoPlugin.COL_PERCENT));
        assertEquals(1_000L, listener.rows.get("total").getLong(SystemInfoPlugin.COL_SAMPLE_TIME));

        scheduler.runOnce();
        assertEquals(List.of("record:total", "record:cpu0", "patch:total", "patch:cpu0"),
                listener.events);
        assertEquals(30.0, listener.patches.get("total").getDouble(SystemInfoPlugin.COL_PERCENT));
        assertEquals(90.0, listener.patches.get("cpu0").getDouble(SystemInfoPlugin.COL_PERCENT));
        // sampleTime advances every sweep — that x advance is what accrues chart points.
        assertEquals(2_000L, listener.patches.get("total").getLong(SystemInfoPlugin.COL_SAMPLE_TIME));
    }

    @Test
    void cpuNonPositiveTickDeltaYieldsZeroAndAVanishedCoreIsDeleted() {
        final ScriptedSampler sampler = new ScriptedSampler().cpu(List.of(
                List.of(new CpuSample("total", 100, 1_000), new CpuSample("cpu0", 50, 500)),
                // total's ticks did not advance (Δtotal 0 → 0%); cpu0 vanished.
                List.of(new CpuSample("total", 900, 1_000))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        plugin.subscribe(table(SystemInfoPlugin.CPU_TABLE, SystemInfoPlugin.COL_CORE), listener);

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(List.of("record:total", "record:cpu0", "patch:total", "delete:cpu0"),
                listener.events);
        assertEquals(0.0, listener.patches.get("total").getDouble(SystemInfoPlugin.COL_PERCENT));
    }

    // ---- memory (slice 2) ----

    @Test
    void memorySeedsPoolsThenPatchesUsageEverySweepAndTotalOnlyOnChange() {
        final ScriptedSampler sampler = new ScriptedSampler().memory(List.of(
                List.of(new MemorySample("physical", 1_000, 400), new MemorySample("swap", 500, 500)),
                List.of(new MemorySample("physical", 1_000, 300), new MemorySample("swap", 600, 500))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        plugin.subscribe(table(SystemInfoPlugin.MEMORY_TABLE, SystemInfoPlugin.COL_ID), listener);

        scheduler.runOnce();
        assertEquals(List.of("record:physical", "record:swap"), listener.events);
        assertEquals(600L, listener.rows.get("physical").getLong(SystemInfoPlugin.COL_USED_BYTES));

        scheduler.runOnce();
        final FieldMap physical = listener.patches.get("physical");
        assertEquals(700L, physical.getLong(SystemInfoPlugin.COL_USED_BYTES));
        assertEquals(70.0, physical.getDouble(SystemInfoPlugin.COL_USED_PERCENT), "used/total × 100 (#123)");
        assertEquals(4, physical.size(), "unchanged totalBytes is not re-sent");
        final FieldMap swap = listener.patches.get("swap");
        assertEquals(600L, swap.getLong(SystemInfoPlugin.COL_TOTAL_BYTES), "a grown pool re-sends total");
    }

    @Test
    void zeroCapacityPoolReadsZeroPercentNeverNaN() {
        final ScriptedSampler sampler = new ScriptedSampler().memory(List.of(
                List.of(new MemorySample("swap", 0, 0))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        plugin.subscribe(table(SystemInfoPlugin.MEMORY_TABLE, SystemInfoPlugin.COL_ID), listener);

        scheduler.runOnce();

        assertEquals(0.0, listener.rows.get("swap").getDouble(SystemInfoPlugin.COL_USED_PERCENT),
                "swapless hosts read 0%, never NaN (the cpu degenerate-case rule)");
    }

    @Test
    void memoryPoolAbsentFromASweepIsDeleted() {
        final ScriptedSampler sampler = new ScriptedSampler().memory(List.of(
                List.of(new MemorySample("physical", 1_000, 400), new MemorySample("swap", 500, 500)),
                // Swap vanished (seam contract, not observed with OSHI today): delete downstream.
                List.of(new MemorySample("physical", 1_000, 400))));
        final SystemInfoPlugin plugin = plugin(sampler, Map.of());
        plugin.subscribe(table(SystemInfoPlugin.MEMORY_TABLE, SystemInfoPlugin.COL_ID), listener);

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(List.of("record:physical", "record:swap", "patch:physical", "delete:swap"),
                listener.events);
    }

    // ---- health (per-subscription, slice 2) ----

    @Test
    void samplerFailuresDegradeHealthAfterThreeAndRecoverOnSuccess() {
        final Deque<List<ProcessSample>> sweeps = new ArrayDeque<>();
        sweeps.add(List.of(sample(1, 0, 0, 1_000)));
        final ScriptedSampler sampler = new ScriptedSampler() {
            @Override
            public List<ProcessSample> processes() {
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
        plugin.subscribe(table(SystemInfoPlugin.CPU_TABLE, SystemInfoPlugin.COL_CORE), listener);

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
        // Nano clock: sweep 1 takes 150ms (> 100ms interval), sweeps 2 and 3 take 1ms.
        final Deque<Long> nanos = new ArrayDeque<>(List.of(
                0L, 150_000_000L, 200_000_000L, 201_000_000L, 300_000_000L, 301_000_000L));
        final SystemInfoPlugin plugin = new SystemInfoPlugin(() -> sampler, nanos::pop, () -> 0L);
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
        assertEquals(Set.of(Capability.SUBSCRIBE), plugin.descriptor().capabilities());
    }

    // ---- harness ----

    private SystemInfoPlugin plugin(final SystemSampler sampler, final Map<String, String> config) {
        final AtomicLong micros = new AtomicLong();
        final SystemInfoPlugin plugin =
                new SystemInfoPlugin(() -> sampler, () -> 0L, () -> micros.addAndGet(1_000));
        plugin.init(new SimplePluginContext("test", config, scheduler));
        plugin.start();
        return plugin;
    }

    private Subscription subscribeProcesses(final SystemInfoPlugin plugin) {
        return plugin.subscribe(table(SystemInfoPlugin.PROCESSES_TABLE, SystemInfoPlugin.COL_PID), listener);
    }

    private static TableSpec table(final String tableId, final String keyColumn) {
        return TableSpec.of(tableId, List.of(keyColumn));
    }

    /** A live process: busy/uptime counters in ms, fixed name/user/state, startTime 50_000_000ms. */
    private static ProcessSample sample(final long pid, final long kernelMs, final long userMs,
            final long upMs) {
        return new ProcessSample(pid, "proc-" + pid, "user", "RUNNING", kernelMs, userMs, upMs,
                1024 * pid, 2, 50_000_000);
    }

    /**
     * Scripted per domain: each sweep list is returned once, then the last repeats; an unscripted
     * domain throws (which doubles as the "failing sampler" fixture for health tests).
     */
    private static class ScriptedSampler implements SystemSampler {

        private final Deque<List<ProcessSample>> processSweeps = new ArrayDeque<>();
        private final Deque<List<CpuSample>> cpuSweeps = new ArrayDeque<>();
        private final Deque<List<MemorySample>> memorySweeps = new ArrayDeque<>();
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

        ScriptedSampler memory(final List<List<MemorySample>> scripted) {
            memorySweeps.addAll(scripted);
            return this;
        }

        @Override
        public List<ProcessSample> processes() {
            if (!processSweeps.isEmpty()) {
                lastProcesses = processSweeps.pop();
            }
            if (lastProcesses == null) {
                throw new IllegalStateException("processes unscripted");
            }
            return lastProcesses;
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

        private final List<String> events = new ArrayList<>();
        private final Map<String, FieldMap> rows = new HashMap<>();
        private final Map<String, FieldMap> patches = new HashMap<>();
        private boolean throwOnNextRecord;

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
}
