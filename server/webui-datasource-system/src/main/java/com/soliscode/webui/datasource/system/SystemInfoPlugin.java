package com.soliscode.webui.datasource.system;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * Host-system data-source plugin ({@code soliscode.system}, SUBSCRIBE capability) for the
 * demo-system application (demo-system-app.md, ADR-0024). Serves three tables sampled from the
 * machine the server runs on via the {@link SystemSampler} seam, all on the host scheduler so a
 * misbehaving listener is contained:
 *
 * <ul>
 * <li>{@code processes} (slice 1, keyed by {@code pid}) — seed full rows, then per sweep patches
 * for changed fields, full rows for new pids, deletes for exited pids;</li>
 * <li>{@code cpu} (slice 2, keyed by {@code core}) — one row per logical core plus {@code total},
 * patched with {@code percent} + {@code sampleTime} every sweep (the time-series x advance);</li>
 * <li>{@code memory} (slice 2, keyed by {@code id}) — the {@code physical}/{@code swap} pools,
 * patched with usage + {@code sampleTime} every sweep.</li>
 * </ul>
 *
 * <p><b>Lazy-native invariant (ADR-0024).</b> This class is instantiated under every monolith
 * profile (the preloaded registry reads {@link #descriptor()}), so the constructor, static state,
 * and {@code descriptor()} reference no OSHI type; {@link OshiSystemSampler} is constructed only
 * in {@link #start()}, which the host calls only when the active metadata declares a
 * {@code soliscode.system} dataSource. {@code NoOshiAtBootTest} pins this with a filtering
 * classloader.
 *
 * <p><b>CPU%.</b> Processes: {@code (ΔkernelTimeMs + ΔuserTimeMs) / ΔupTimeMs × 100} between
 * consecutive samples of the same {@code (pid, startTimeMs)} identity. Cores:
 * {@code Δbusy/Δtotal × 100} between consecutive cumulative tick sums. Both emit {@code 0} on
 * first sight and whenever the denominator's delta is not positive (never NaN/Infinity); a known
 * pid with a changed {@code startTimeMs} is a recycled pid — delete + fresh full row.
 *
 * <p><b>Cap.</b> {@code processLimit > 0} keeps the top-N by CPU% (ties by pid, ascending) with
 * explicit deletes for rows that fall out. The cap engages from the <em>second</em> sweep — the
 * first sweep's CPU% is uniformly zero, so it seeds uncapped rather than selecting an arbitrary N.
 * Evicted-but-live pids keep advancing their counters, so a process that heats up re-enters.
 *
 * <p><b>Health is per-subscription</b> (the slice-1 constraint, discharged in slice 2): each
 * subscription owns its failure streak (3 consecutive sampler failures → DEGRADED) and its
 * sweep-overrun state; {@link #health()} reports the worst state across active subscriptions, so
 * one table's healthy sweep never resets another's streak.
 */
public final class SystemInfoPlugin implements DataSourcePlugin {

    /** The slice-1 table id (demo-system-app.md). */
    public static final String PROCESSES_TABLE = "processes";
    public static final String COL_PID = "pid";
    public static final String COL_NAME = "name";
    public static final String COL_USER = "user";
    public static final String COL_STATE = "state";
    public static final String COL_CPU_PERCENT = "cpuPercent";
    public static final String COL_RSS_BYTES = "rssBytes";
    public static final String COL_THREAD_COUNT = "threadCount";
    public static final String COL_START_TIME = "startTime";

    /** The slice-2 per-core cpu table ({@code total} + {@code cpu0}…{@code cpuN}). */
    public static final String CPU_TABLE = "cpu";
    public static final String COL_CORE = "core";
    public static final String COL_PERCENT = "percent";
    /** Shared by the cpu and memory tables: wall-clock micros at the sweep — the time x-axis. */
    public static final String COL_SAMPLE_TIME = "sampleTime";

    /** The slice-2 memory table ({@code physical} and {@code swap} pools). */
    public static final String MEMORY_TABLE = "memory";
    public static final String COL_ID = "id";
    public static final String COL_TOTAL_BYTES = "totalBytes";
    public static final String COL_USED_BYTES = "usedBytes";
    public static final String COL_AVAILABLE_BYTES = "availableBytes";
    /** used/total × 100 (float64), {@code 0} when {@code totalBytes ≤ 0} — the gauge feed (#123). */
    public static final String COL_USED_PERCENT = "usedPercent";

    private static final String PLUGIN_ID = "soliscode.system";
    private static final int DEFAULT_SAMPLE_INTERVAL_MS = 2000;
    private static final int MIN_SAMPLE_INTERVAL_MS = 100;
    /** Consecutive sampler failures before health degrades (demo-system-app.md §failure modes). */
    private static final int DEGRADE_AFTER_FAILURES = 3;

    private final Supplier<SystemSampler> samplerFactory;
    private final LongSupplier nanoClock;
    private final LongSupplier microsClock;
    private final Set<SweepSubscription> active = ConcurrentHashMap.newKeySet();

    private PluginContext ctx;
    private SystemSampler sampler;
    private volatile HealthStatus lifecycle = HealthStatus.down("not started");
    private volatile int sampleIntervalMs = DEFAULT_SAMPLE_INTERVAL_MS;
    private volatile int processLimit;

    /** Production: the OSHI sampler (created lazily in {@link #start()}) and the system clocks. */
    public SystemInfoPlugin() {
        this(SystemInfoPlugin::createOshiSampler, System::nanoTime, SystemInfoPlugin::nowMicros);
    }

    /** Test seam: inject a deterministic sampler factory and clocks. */
    SystemInfoPlugin(final Supplier<SystemSampler> factory, final LongSupplier clock,
            final LongSupplier microsSupplier) {
        this.samplerFactory = factory;
        this.nanoClock = clock;
        this.microsClock = microsSupplier;
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(0, 2, 0), Version.of(0, 2, 0),
                Set.of(Capability.SUBSCRIBE), Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.sampleIntervalMs = Math.max(MIN_SAMPLE_INTERVAL_MS,
                context.config().getInt("sampleIntervalMs", DEFAULT_SAMPLE_INTERVAL_MS));
        this.processLimit = Math.max(0, context.config().getInt("processLimit", 0));
    }

    @Override
    public void start() {
        // The one place native code loads (ADR-0024): the OSHI sampler is created only when the host
        // actually starts this source — never at class load, construction, or descriptor().
        sampler = samplerFactory.get();
        lifecycle = HealthStatus.up();
    }

    @Override
    public void stop() {
        for (final SweepSubscription subscription : active) {
            subscription.close();
        }
        active.clear();
        lifecycle = HealthStatus.down("stopped");
    }

    /** The worst state across active subscriptions (each owns its streak/overrun), gated on lifecycle. */
    @Override
    public HealthStatus health() {
        final HealthStatus base = lifecycle;
        if (base.state() == HealthStatus.State.DOWN) {
            return base;
        }
        HealthStatus worst = base;
        for (final SweepSubscription subscription : active) {
            final HealthStatus local = subscription.local();
            if (local.state().ordinal() > worst.state().ordinal()) {
                worst = local;
            }
        }
        return worst;
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        final SweepSubscription subscription = switch (table.tableId()) {
            case PROCESSES_TABLE -> new ProcessesSubscription(listener);
            case CPU_TABLE -> new CpuSubscription(listener);
            case MEMORY_TABLE -> new MemorySubscription(listener);
            default -> throw new IllegalArgumentException("plugin " + PLUGIN_ID + " serves only '"
                    + PROCESSES_TABLE + "'/'" + CPU_TABLE + "'/'" + MEMORY_TABLE + "', not '"
                    + table.tableId() + "'");
        };
        final Duration period = Duration.ofMillis(sampleIntervalMs);
        subscription.bind(ctx.scheduler().scheduleAtFixedRate(subscription::sweep, Duration.ZERO, period));
        active.add(subscription);
        return subscription;
    }

    private static SystemSampler createOshiSampler() {
        return new OshiSystemSampler();
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }

    /** CPU% between two samples of the same process; {@code 0} when the denominator is not positive. */
    private static double processCpuPercent(final ProcessSample prior, final ProcessSample current) {
        final long upDelta = current.upTimeMs() - prior.upTimeMs();
        if (upDelta <= 0) {
            return 0.0;
        }
        final long busyDelta = (current.kernelTimeMs() - prior.kernelTimeMs())
                + (current.userTimeMs() - prior.userTimeMs());
        return Math.max(0.0, busyDelta * 100.0 / upDelta);
    }

    /** Core CPU% between two cumulative tick sums, clamped to [0, 100]; {@code 0} on Δtotal ≤ 0. */
    private static double coreCpuPercent(final CpuSample prior, final CpuSample current) {
        final long totalDelta = current.totalTicks() - prior.totalTicks();
        if (totalDelta <= 0) {
            return 0.0;
        }
        final long busyDelta = current.busyTicks() - prior.busyTicks();
        return Math.min(100.0, Math.max(0.0, busyDelta * 100.0 / totalDelta));
    }

    private static FieldMap processRow(final ProcessSample sample, final double cpu) {
        return FieldMap.builder()
                .int64(COL_PID, sample.pid())
                .string(COL_NAME, sample.name())
                .string(COL_USER, sample.user())
                .string(COL_STATE, sample.state())
                .float64(COL_CPU_PERCENT, cpu)
                .int64(COL_RSS_BYTES, sample.rssBytes())
                .int64(COL_THREAD_COUNT, sample.threadCount())
                // The metadata `timestamp` type's carrier is int64 epoch MICROseconds (FieldMap
                // convention); the sampler reports milliseconds.
                .int64(COL_START_TIME, sample.startTimeMs() * 1000)
                .build();
    }

    /** The changed columns between two same-identity samples, or an empty map when nothing changed. */
    private static FieldMap changedProcessFields(final ProcessSample prior, final double priorCpu,
            final ProcessSample current, final double cpu) {
        final FieldMap.Builder patch = FieldMap.builder();
        boolean changed = false;
        if (!prior.name().equals(current.name())) {
            patch.string(COL_NAME, current.name());
            changed = true;
        }
        if (!prior.user().equals(current.user())) {
            patch.string(COL_USER, current.user());
            changed = true;
        }
        if (!prior.state().equals(current.state())) {
            patch.string(COL_STATE, current.state());
            changed = true;
        }
        if (Double.compare(priorCpu, cpu) != 0) {
            patch.float64(COL_CPU_PERCENT, cpu);
            changed = true;
        }
        if (prior.rssBytes() != current.rssBytes()) {
            patch.int64(COL_RSS_BYTES, current.rssBytes());
            changed = true;
        }
        if (prior.threadCount() != current.threadCount()) {
            patch.int64(COL_THREAD_COUNT, current.threadCount());
            changed = true;
        }
        return changed ? patch.build() : FieldMap.empty();
    }

    /**
     * One subscription's sweep loop, per-subscription health, and close/bind plumbing. Sweeps for a
     * handle run serialized (scheduler contract); a sampler failure fails that sweep only, while a
     * listener exception escapes to the (containing) scheduler and the next sweep re-diffs.
     */
    private abstract class SweepSubscription implements Subscription {

        final SubscriptionListener listener;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<ScheduledHandle> handle = new AtomicReference<>();
        private volatile HealthStatus local = HealthStatus.up();
        private int failures;

        SweepSubscription(final SubscriptionListener subscriptionListener) {
            this.listener = subscriptionListener;
        }

        /** The sweep body: sample (via {@link #guarded}) and emit. */
        abstract void doSweep(long startNanos);

        final void sweep() {
            if (isClosed()) {
                return;
            }
            doSweep(nanoClock.getAsLong());
        }

        /** Runs one sampler call; a RuntimeException counts toward this subscription's streak. */
        final <T> T guarded(final Supplier<T> samplerCall, final String what) {
            try {
                final T result = samplerCall.get();
                failures = 0;
                return result;
            } catch (final RuntimeException e) {
                failures++;
                if (failures >= DEGRADE_AFTER_FAILURES) {
                    local = HealthStatus.degraded(what + " sampling failing: " + e.getMessage());
                }
                ctx.logger().log(System.Logger.Level.WARNING, what + " sweep failed", e);
                return null;
            }
        }

        /** Post-emit bookkeeping: the overrun guard + the measured sweep-cost DEBUG log. */
        final void sweepFinished(final long startNanos, final int items, final String what) {
            final long elapsedMs = (nanoClock.getAsLong() - startNanos) / 1_000_000;
            if (elapsedMs > sampleIntervalMs) {
                local = HealthStatus.degraded(
                        what + " sweep took " + elapsedMs + "ms > " + sampleIntervalMs + "ms");
                ctx.logger().log(System.Logger.Level.WARNING,
                        "{0} sweep overran its interval: {1}ms > {2}ms", what, elapsedMs, sampleIntervalMs);
            } else {
                local = HealthStatus.up();
                ctx.logger().log(System.Logger.Level.DEBUG,
                        "{0} sweep took {1}ms ({2} items)", what, elapsedMs, items);
            }
        }

        final HealthStatus local() {
            return local;
        }

        final void bind(final ScheduledHandle scheduledHandle) {
            handle.set(scheduledHandle);
        }

        final boolean isClosed() {
            return closed.get();
        }

        @Override
        public final void close() {
            if (closed.compareAndSet(false, true)) {
                final ScheduledHandle scheduledHandle = handle.get();
                if (scheduledHandle != null) {
                    scheduledHandle.cancel();
                }
                active.remove(this);
            }
        }
    }

    /** The slice-1 processes stream: diff-based patches, pid recycling, top-N cap. */
    private final class ProcessesSubscription extends SweepSubscription {

        // Two separate roles (a single map made cap eviction sticky — an evicted pid lost its
        // counters, pinned its CPU% at 0, and could never re-enter the top-N):
        // `tracked` holds the prior sample + CPU% for EVERY pid seen in the last sweep (identity +
        // delta state, advanced even while evicted); `emitted` is what is live downstream.
        // Only touched on the sweep thread.
        private final Map<Long, Tracked> tracked = new HashMap<>();
        private final Set<Long> emitted = new LinkedHashSet<>();
        private boolean firstSweepDone;

        ProcessesSubscription(final SubscriptionListener subscriptionListener) {
            super(subscriptionListener);
        }

        @Override
        void doSweep(final long startNanos) {
            final List<ProcessSample> samples = guarded(sampler::processes, "process");
            if (samples == null) {
                return;
            }
            apply(samples);
            sweepFinished(startNanos, samples.size(), "process");
        }

        private void apply(final List<ProcessSample> samples) {
            final Map<Long, ProcessSample> current = new LinkedHashMap<>();
            for (final ProcessSample sample : samples) {
                current.put(sample.pid(), sample);
            }
            final Map<Long, Double> cpu = new HashMap<>();
            for (final ProcessSample sample : current.values()) {
                final Tracked prior = tracked.get(sample.pid());
                final boolean sameIdentity = prior != null
                        && prior.sample().startTimeMs() == sample.startTimeMs();
                cpu.put(sample.pid(), sameIdentity ? processCpuPercent(prior.sample(), sample) : 0.0);
            }
            final Map<Long, ProcessSample> kept = applyCap(current, cpu);

            // Pure state first (no listener calls, cannot throw): exited pids drop all state;
            // live-but-evicted pids ADVANCE their counters so their CPU% keeps competing for
            // re-entry (advancing them under a cap is what makes eviction non-sticky).
            tracked.keySet().removeIf(pid -> !current.containsKey(pid));
            for (final ProcessSample sample : current.values()) {
                if (!kept.containsKey(sample.pid())) {
                    tracked.put(sample.pid(), new Tracked(sample, cpu.get(sample.pid())));
                }
            }

            // Deletes: anything live downstream that is no longer kept (exited or cap-evicted).
            for (final Long pid : List.copyOf(emitted)) {
                if (kept.containsKey(pid)) {
                    continue;
                }
                if (isClosed()) {
                    return;
                }
                listener.onDelete(pidKey(pid));
                emitted.remove(pid);
            }
            for (final ProcessSample sample : kept.values()) {
                if (isClosed()) {
                    return;
                }
                final double sampleCpu = cpu.get(sample.pid());
                final Tracked prior = tracked.get(sample.pid());
                if (!emitted.contains(sample.pid())) {
                    listener.onRecord(pidKey(sample.pid()), processRow(sample, sampleCpu));
                    emitted.add(sample.pid());
                } else if (prior == null || prior.sample().startTimeMs() != sample.startTimeMs()) {
                    // Recycled pid: a different process under the same key — replace wholesale.
                    listener.onDelete(pidKey(sample.pid()));
                    listener.onRecord(pidKey(sample.pid()), processRow(sample, sampleCpu));
                } else {
                    final FieldMap changed =
                            changedProcessFields(prior.sample(), prior.cpuPercent(), sample, sampleCpu);
                    if (changed.size() > 0) {
                        listener.onPatch(pidKey(sample.pid()), changed);
                    }
                }
                // Advance only after successful delivery so a contained listener failure re-diffs here.
                tracked.put(sample.pid(), new Tracked(sample, sampleCpu));
            }
            firstSweepDone = true;
        }

        /** Top-N by CPU% (ties by pid) from the second sweep on; the full sweep before that. */
        private Map<Long, ProcessSample> applyCap(final Map<Long, ProcessSample> current,
                final Map<Long, Double> cpu) {
            if (processLimit <= 0 || !firstSweepDone || current.size() <= processLimit) {
                return current;
            }
            final List<ProcessSample> ranked = new ArrayList<>(current.values());
            ranked.sort(Comparator
                    .comparingDouble((ProcessSample sample) -> cpu.get(sample.pid())).reversed()
                    .thenComparingLong(ProcessSample::pid));
            final Map<Long, ProcessSample> kept = new LinkedHashMap<>();
            for (final ProcessSample sample : ranked.subList(0, processLimit)) {
                kept.put(sample.pid(), sample);
            }
            return kept;
        }

        private RecordKey pidKey(final long pid) {
            return RecordKey.of(Long.toString(pid));
        }
    }

    /**
     * The slice-2 per-core cpu stream: seed a row per core, then patch {@code percent} +
     * {@code sampleTime} EVERY sweep — the x advance is what accrues chart points.
     */
    private final class CpuSubscription extends SweepSubscription {

        private final Map<String, CpuSample> prior = new HashMap<>();

        CpuSubscription(final SubscriptionListener subscriptionListener) {
            super(subscriptionListener);
        }

        @Override
        void doSweep(final long startNanos) {
            final List<CpuSample> samples = guarded(sampler::cpu, "cpu");
            if (samples == null) {
                return;
            }
            final long sampleTime = microsClock.getAsLong();
            final Set<String> seen = new LinkedHashSet<>();
            for (final CpuSample sample : samples) {
                if (isClosed()) {
                    return;
                }
                seen.add(sample.core());
                final CpuSample previous = prior.get(sample.core());
                final double percent = previous == null ? 0.0 : coreCpuPercent(previous, sample);
                if (previous == null) {
                    listener.onRecord(RecordKey.of(sample.core()), FieldMap.builder()
                            .string(COL_CORE, sample.core())
                            .float64(COL_PERCENT, percent)
                            .int64(COL_SAMPLE_TIME, sampleTime)
                            .build());
                } else {
                    listener.onPatch(RecordKey.of(sample.core()), FieldMap.builder()
                            .float64(COL_PERCENT, percent)
                            .int64(COL_SAMPLE_TIME, sampleTime)
                            .build());
                }
                prior.put(sample.core(), sample);
            }
            for (final String core : List.copyOf(prior.keySet())) {
                if (!seen.contains(core)) {
                    if (isClosed()) {
                        return;
                    }
                    listener.onDelete(RecordKey.of(core));   // a core vanished (virtualized hosts)
                    prior.remove(core);
                }
            }
            sweepFinished(startNanos, samples.size(), "cpu");
        }
    }

    /** The slice-2 memory stream: {@code physical}/{@code swap} rows, usage patched every sweep. */
    private final class MemorySubscription extends SweepSubscription {

        private final Set<String> emitted = new LinkedHashSet<>();
        private final Map<String, Long> lastTotal = new HashMap<>();

        MemorySubscription(final SubscriptionListener subscriptionListener) {
            super(subscriptionListener);
        }

        @Override
        void doSweep(final long startNanos) {
            final List<MemorySample> samples = guarded(sampler::memory, "memory");
            if (samples == null) {
                return;
            }
            final long sampleTime = microsClock.getAsLong();
            final Set<String> seen = new LinkedHashSet<>();
            for (final MemorySample sample : samples) {
                seen.add(sample.id());
                if (isClosed()) {
                    return;
                }
                final long used = sample.totalBytes() - sample.availableBytes();
                // The degenerate case matches the cpu rule (demo-system-app.md §Slice 2b): a
                // zero-capacity pool (swap on swapless hosts) reads 0%, never NaN.
                final double usedPercent =
                        sample.totalBytes() <= 0 ? 0.0 : used * 100.0 / sample.totalBytes();
                if (!emitted.contains(sample.id())) {
                    listener.onRecord(RecordKey.of(sample.id()), FieldMap.builder()
                            .string(COL_ID, sample.id())
                            .int64(COL_TOTAL_BYTES, sample.totalBytes())
                            .int64(COL_USED_BYTES, used)
                            .int64(COL_AVAILABLE_BYTES, sample.availableBytes())
                            .float64(COL_USED_PERCENT, usedPercent)
                            .int64(COL_SAMPLE_TIME, sampleTime)
                            .build());
                    emitted.add(sample.id());
                } else {
                    final FieldMap.Builder patch = FieldMap.builder()
                            .int64(COL_USED_BYTES, used)
                            .int64(COL_AVAILABLE_BYTES, sample.availableBytes())
                            .float64(COL_USED_PERCENT, usedPercent)
                            .int64(COL_SAMPLE_TIME, sampleTime);
                    final Long priorTotal = lastTotal.get(sample.id());
                    if (priorTotal == null || priorTotal != sample.totalBytes()) {
                        patch.int64(COL_TOTAL_BYTES, sample.totalBytes());
                    }
                    listener.onPatch(RecordKey.of(sample.id()), patch.build());
                }
                lastTotal.put(sample.id(), sample.totalBytes());
            }
            // Keyed-table stream contract: a pool absent from this sweep is deleted downstream
            // (mirrors the cpu `seen` pass; the OSHI sampler always returns both pools today).
            for (final String id : List.copyOf(emitted)) {
                if (!seen.contains(id)) {
                    if (isClosed()) {
                        return;
                    }
                    listener.onDelete(RecordKey.of(id));
                    emitted.remove(id);
                    lastTotal.remove(id);
                }
            }
            sweepFinished(startNanos, samples.size(), "memory");
        }
    }

    /** A pid's last successfully-emitted state: the sample and the CPU% computed for it. */
    private record Tracked(ProcessSample sample, double cpuPercent) {
    }
}
