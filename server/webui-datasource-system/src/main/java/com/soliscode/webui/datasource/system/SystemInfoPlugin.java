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
import java.util.concurrent.atomic.AtomicInteger;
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
 * demo-system application (demo-system-app.md, ADR-0024). Slice 1 serves one table —
 * {@code processes}, keyed by {@code pid} — sampled from the machine the server runs on via the
 * {@link ProcessSampler} seam: on subscribe it seeds a full row per live process, then per sweep
 * emits patches for changed fields, full rows for new pids, and deletes for exited pids, all on the
 * host scheduler so a misbehaving listener is contained.
 *
 * <p><b>Lazy-native invariant (ADR-0024).</b> This class is instantiated under every monolith
 * profile (the preloaded registry reads {@link #descriptor()}), so the constructor, static state,
 * and {@code descriptor()} reference no OSHI type; {@link OshiProcessSampler} is constructed only
 * in {@link #start()}, which the host calls only when the active metadata declares a
 * {@code soliscode.system} dataSource. {@code NoOshiAtBootTest} pins this with a filtering
 * classloader.
 *
 * <p><b>CPU%.</b> {@code (ΔkernelTimeMs + ΔuserTimeMs) / ΔupTimeMs × 100} between consecutive
 * samples of the same {@code (pid, startTimeMs)} identity — {@code 0} on first sight and whenever
 * {@code ΔupTimeMs ≤ 0} (never NaN/Infinity). A known pid with a changed {@code startTimeMs} is a
 * recycled pid: delete + fresh full row, prior counters reset.
 *
 * <p><b>Cap.</b> {@code processLimit > 0} keeps the top-N by CPU% (ties by pid, ascending) with
 * explicit deletes for rows that fall out. The cap engages from the <em>second</em> sweep — the
 * first sweep's CPU% is uniformly zero, so it seeds uncapped rather than selecting an arbitrary N.
 * Evicted-but-live pids keep advancing their counters, so a process that heats up re-enters.
 *
 * <p><b>Slice-2 constraint.</b> {@code health}/{@code consecutiveFailures} are per-PLUGIN but
 * written by every subscription's sweep — correct while this plugin serves exactly one table.
 * When slice 2 adds {@code cpu}/{@code memory} tables (demo-system-app.md roadmap), move both
 * into the subscription (or aggregate) — otherwise one table's healthy sweep resets another's
 * failure streak, and the host publishes the flap to ALL the source's tables.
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

    private static final String PLUGIN_ID = "soliscode.system";
    private static final int DEFAULT_SAMPLE_INTERVAL_MS = 2000;
    private static final int MIN_SAMPLE_INTERVAL_MS = 100;
    /** Consecutive sampler failures before health degrades (demo-system-app.md §failure modes). */
    private static final int DEGRADE_AFTER_FAILURES = 3;

    private final Supplier<ProcessSampler> samplerFactory;
    private final LongSupplier nanoClock;
    private final Set<SweepSubscription> active = ConcurrentHashMap.newKeySet();
    private final AtomicReference<HealthStatus> health =
            new AtomicReference<>(HealthStatus.down("not started"));
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    private PluginContext ctx;
    private ProcessSampler sampler;
    private volatile int sampleIntervalMs = DEFAULT_SAMPLE_INTERVAL_MS;
    private volatile int processLimit;

    /** Production: the OSHI sampler (created lazily in {@link #start()}) and the system nano clock. */
    public SystemInfoPlugin() {
        this(SystemInfoPlugin::createOshiSampler, System::nanoTime);
    }

    /** Test seam: inject a deterministic sampler factory and clock. */
    SystemInfoPlugin(final Supplier<ProcessSampler> factory, final LongSupplier clock) {
        this.samplerFactory = factory;
        this.nanoClock = clock;
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(0, 1, 0), Version.of(0, 2, 0),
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
        consecutiveFailures.set(0);
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        for (final SweepSubscription subscription : active) {
            subscription.close();
        }
        active.clear();
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        if (!PROCESSES_TABLE.equals(table.tableId())) {
            throw new IllegalArgumentException(
                    "plugin " + PLUGIN_ID + " serves only '" + PROCESSES_TABLE + "', not '" + table.tableId() + "'");
        }
        final SweepSubscription subscription = new SweepSubscription(listener);
        final Duration period = Duration.ofMillis(sampleIntervalMs);
        subscription.bind(ctx.scheduler().scheduleAtFixedRate(subscription::sweep, Duration.ZERO, period));
        active.add(subscription);
        return subscription;
    }

    private static ProcessSampler createOshiSampler() {
        return new OshiProcessSampler();
    }

    /** CPU% between two samples of the same process; {@code 0} when the denominator is not positive. */
    private static double cpuPercent(final ProcessSample prior, final ProcessSample current) {
        final long upDelta = current.upTimeMs() - prior.upTimeMs();
        if (upDelta <= 0) {
            return 0.0;
        }
        final long busyDelta = (current.kernelTimeMs() - prior.kernelTimeMs())
                + (current.userTimeMs() - prior.userTimeMs());
        return Math.max(0.0, busyDelta * 100.0 / upDelta);
    }

    private static FieldMap fullRow(final ProcessSample sample, final double cpu) {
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
    private static FieldMap changedFields(final ProcessSample prior, final double priorCpu,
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

    /** One subscription's sweep loop and per-pid state; all sweeps for a handle run serialized. */
    private final class SweepSubscription implements Subscription {

        private final SubscriptionListener listener;
        private final AtomicBoolean closed = new AtomicBoolean();
        // Two separate roles (a single map made cap eviction sticky — an evicted pid lost its
        // counters, pinned its CPU% at 0, and could never re-enter the top-N):
        // `tracked` holds the prior sample + CPU% for EVERY pid seen in the last sweep (identity +
        // delta state, advanced even while evicted); `emitted` is what is live downstream.
        // Only touched on the sweep thread.
        private final Map<Long, Tracked> tracked = new HashMap<>();
        private final Set<Long> emitted = new LinkedHashSet<>();
        private final AtomicReference<ScheduledHandle> handle = new AtomicReference<>();
        private boolean firstSweepDone;

        SweepSubscription(final SubscriptionListener subscriptionListener) {
            this.listener = subscriptionListener;
        }

        void bind(final ScheduledHandle scheduledHandle) {
            handle.set(scheduledHandle);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                final ScheduledHandle scheduledHandle = handle.get();
                if (scheduledHandle != null) {
                    scheduledHandle.cancel();
                }
                active.remove(this);
            }
        }

        boolean isClosed() {
            return closed.get();
        }

        /**
         * One sweep: sample, compute CPU%, apply the cap, then emit deletes/records/patches. A sampler
         * failure fails this sweep only (health degrades after {@link #DEGRADE_AFTER_FAILURES} in a
         * row); a listener exception escapes to the scheduler (contained) and the next sweep re-diffs
         * against the last successfully-tracked state, so delivery self-heals per key.
         */
        void sweep() {
            if (isClosed()) {
                return;
            }
            final long startNanos = nanoClock.getAsLong();
            final List<ProcessSample> samples;
            try {
                samples = sampler.sample();
            } catch (final RuntimeException e) {
                if (consecutiveFailures.incrementAndGet() >= DEGRADE_AFTER_FAILURES) {
                    health.set(HealthStatus.degraded("process sampling failing: " + e.getMessage()));
                }
                ctx.logger().log(System.Logger.Level.WARNING, "process sweep failed", e);
                return;
            }
            consecutiveFailures.set(0);
            apply(samples);
            final long elapsedMs = (nanoClock.getAsLong() - startNanos) / 1_000_000;
            if (elapsedMs > sampleIntervalMs) {
                // Overrun guard (demo-system-app.md): never overlapping (scheduler contract), but a sweep
                // slower than the interval means back-to-back sweeps — surface it instead of pegging quietly.
                health.set(HealthStatus.degraded("sweep took " + elapsedMs + "ms > " + sampleIntervalMs + "ms"));
                ctx.logger().log(System.Logger.Level.WARNING,
                        "process sweep overran its interval: {0}ms > {1}ms", elapsedMs, sampleIntervalMs);
            } else {
                health.set(HealthStatus.up());
                // The design's measured acceptance criterion (demo-system-app.md §performance):
                // normal sweep cost is observable, not just the overrun case.
                ctx.logger().log(System.Logger.Level.DEBUG,
                        "process sweep took {0}ms ({1} processes)", elapsedMs, samples.size());
            }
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
                cpu.put(sample.pid(), sameIdentity ? cpuPercent(prior.sample(), sample) : 0.0);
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
                listener.onDelete(key(pid));
                emitted.remove(pid);
            }
            for (final ProcessSample sample : kept.values()) {
                if (isClosed()) {
                    return;
                }
                final double sampleCpu = cpu.get(sample.pid());
                final Tracked prior = tracked.get(sample.pid());
                if (!emitted.contains(sample.pid())) {
                    listener.onRecord(key(sample.pid()), fullRow(sample, sampleCpu));
                    emitted.add(sample.pid());
                } else if (prior == null || prior.sample().startTimeMs() != sample.startTimeMs()) {
                    // Recycled pid: a different process under the same key — replace wholesale.
                    listener.onDelete(key(sample.pid()));
                    listener.onRecord(key(sample.pid()), fullRow(sample, sampleCpu));
                } else {
                    final FieldMap changed = changedFields(prior.sample(), prior.cpuPercent(), sample, sampleCpu);
                    if (changed.size() > 0) {
                        listener.onPatch(key(sample.pid()), changed);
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

        private RecordKey key(final long pid) {
            return RecordKey.of(Long.toString(pid));
        }
    }

    /** A pid's last successfully-emitted state: the sample and the CPU% computed for it. */
    private record Tracked(ProcessSample sample, double cpuPercent) {
    }
}
