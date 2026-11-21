/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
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
 * <li>{@code cpu-history} (slice 4, keyed by {@code sampleId}) — ONE ROW PER CORE PER SWEEP for
 * every logical core plus {@code total}, never patched;</li>
 * <li>{@code memory-history} (slice 4, keyed by {@code sampleId}) — one row per pool per sweep for
 * the {@code physical}/{@code swap} pools.</li>
 * </ul>
 *
 * <p><b>History, not current value</b> (#136). The {@code cpu}/{@code memory} tables the charts and
 * gauges bind are no longer served here: they are VIRTUAL tables the metadata derives from these two
 * with {@code groupBy} + {@code last(of: X, by: sampleTime)}, so the current value cannot disagree
 * with the history it comes from. This plugin only writes samples — and bounds them.
 *
 * <p><b>The retention bound is the plugin's.</b> {@code historyWindowMs} (default 10 minutes,
 * floored at {@code sampleIntervalMs}) is how much history a history subscription promises to hold;
 * it deletes rows older than that. Three consequences worth stating, each load-bearing:
 *
 * <ul>
 * <li>the sweep runs <b>unconditionally on every tick</b>, before the sampler call — a promise of
 * "at most {@code historyWindowMs}" must not be suspended by a sampler fault, and the guarded call
 * returns early on failure. So a THROWING sampler ages its group out over the window (the derived
 * dial returns to awaiting) rather than freezing on its last value;</li>
 * <li>history is <b>adapter-tenure-scoped</b>: the ledger of what to age out lives on the
 * subscription, so a restart could never reach pre-restart keys — they would leak permanently into
 * the UI-server's long-lived materialized table and the aggregate's index. A history subscription
 * therefore emits {@code onClear()} as its first act on (re)subscribe, and a source restart starts
 * history empty;</li>
 * <li>a <b>vanished</b> core or pool takes its history with it. An aggregate deletes a group only
 * when its last member leaves, so retaining the history of a removed core would leave the derived
 * row frozen at a stale reading for the whole window instead of vanishing at once, as it does
 * today.</li>
 * </ul>
 *
 * <p><b>{@code sampleTime} is monotonic within a tenure</b>, anchored to wall-clock once at
 * {@link #start()} and advanced by the injected nano clock. It is half of the row key AND the
 * {@code by} column of the derived {@code last}, so an NTP step backwards would otherwise both pin
 * the dial to a future sample and silently overwrite a distinct one.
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
    /**
     * The threads of ONE process — the first PARAMETERISED table in this repo (ADR-0035).
     *
     * <p>It is parameterised because "all threads" is not a listing anyone wants: a host runs tens of
     * thousands, and the source would have to invent a value to proceed. Scoped to a pid it is a
     * single cheap read, which is exactly the distinction §1 draws between a param and a filter.
     */
    public static final String THREADS_TABLE = "threads";
    /** {@link #THREADS_TABLE}: the OS thread id (int64), the second half of the {@code (pid, tid)} key. */
    public static final String COL_TID = "tid";
    /** {@link #THREADS_TABLE}: cumulative kernel-mode CPU time (int64), milliseconds. */
    public static final String COL_KERNEL_TIME_MS = "kernelTimeMs";
    /** {@link #THREADS_TABLE}: cumulative user-mode CPU time (int64), milliseconds. */
    public static final String COL_USER_TIME_MS = "userTimeMs";
    /** {@link #THREADS_TABLE}: time since the thread started (int64), milliseconds. */
    public static final String COL_UP_TIME_MS = "upTimeMs";
    /**
     * The OS process id (int64): the {@link #PROCESSES_TABLE} key, and the first half of the
     * {@link #THREADS_TABLE} key.
     */
    public static final String COL_PID = "pid";
    /** The process or thread name (string); may be empty without privileges, and for threads on macOS. */
    public static final String COL_NAME = "name";
    /** {@link #PROCESSES_TABLE}: the owning user (string); may be empty without privileges. */
    public static final String COL_USER = "user";
    /** The scheduler state name (string), e.g. {@code RUNNING} or {@code SLEEPING}. */
    public static final String COL_STATE = "state";
    /** {@link #PROCESSES_TABLE}: CPU% since the previous sweep (float64); {@code 0} on first sight. */
    public static final String COL_CPU_PERCENT = "cpuPercent";
    /** {@link #PROCESSES_TABLE}: resident set size (int64), bytes. */
    public static final String COL_RSS_BYTES = "rssBytes";
    /** {@link #PROCESSES_TABLE}: current thread count (int64). */
    public static final String COL_THREAD_COUNT = "threadCount";
    /**
     * The start time (int64). On {@link #PROCESSES_TABLE} it is epoch MICROseconds (the metadata
     * {@code timestamp} carrier); on {@link #THREADS_TABLE} it is epoch milliseconds, as sampled.
     */
    public static final String COL_START_TIME = "startTime";
    /**
     * The DETAIL columns (#180 slice 3) — shown by the record view, not by the list. This one is the
     * full command line (string), empty unless identifying fields are enabled.
     */
    public static final String COL_COMMAND_LINE = "commandLine";
    /** DETAIL: the executable's path (string), empty unless identifying fields are enabled. */
    public static final String COL_PATH = "path";
    /** DETAIL: the process's working directory (string), empty unless identifying fields are enabled. */
    public static final String COL_WORKING_DIR = "workingDirectory";
    /** DETAIL: the parent process id (int64). */
    public static final String COL_PARENT_PID = "parentPid";
    /** The platform's process or thread priority (int64): a DETAIL column on processes, a list column on threads. */
    public static final String COL_PRIORITY = "priority";
    /** DETAIL: virtual memory size (int64), bytes. */
    public static final String COL_VIRTUAL_BYTES = "virtualBytes";
    /** DETAIL: open file handles (int64), {@code -1} where the platform does not report it. */
    public static final String COL_OPEN_FILES = "openFiles";

    /** SIGTERM a process (POSIX); see {@link #execute} on what this means on Windows. */
    public static final String KILL_COMMAND_ID = "cmd.killProcess";
    /** SIGKILL a process (POSIX). */
    public static final String FORCE_KILL_COMMAND_ID = "cmd.forceKillProcess";
    /**
     * The process id — a command's target, and since ADR-0035 also the {@link #THREADS_TABLE} scope.
     *
     * <p>One constant for both because it is one thing: the id of the process being acted on or
     * enumerated. The two uses differ in what happens to it, not in what it is.
     */
    public static final String PARAM_PID = "pid";
    /**
     * The start time the CLIENT saw, epoch micros — the pid-reuse discriminator (#155).
     *
     * Declared {@code int64} rather than {@code timestamp} on purpose, and NAMED for its unit. The
     * client's timestamp contract works in epoch MILLIS and multiplies by 1000 for the wire, while
     * the {@code startTime} column already carries micros — binding the column to a timestamp param
     * therefore sent micros x 1000, which this command correctly rejected as a reused pid. Nothing
     * here is user-facing (the action submits with no form), so the param is an opaque identity
     * token and the asymmetry simply does not arise.
     *
     * A pid alone does not identify a process. Between the sweep that drew the row and the click,
     * the target can exit and the OS can reuse its pid for another process owned by the same user;
     * both the self-check and the owner-check would then pass on the wrong process. The identity is
     * {@code (pid, startTimeMs)}, which is the same identity this plugin's CPU% delta already uses
     * and which {@link ProcessSample} documents as the reuse discriminator.
     */
    public static final String PARAM_STARTED_AT = "startedAtMicros";

    /** The per-core cpu history ({@code total} + {@code cpu0}…{@code cpuN}), one row per sweep. */
    public static final String CPU_HISTORY_TABLE = "cpu-history";
    /** {@link #CPU_HISTORY_TABLE}: the series key (string), {@code total} or {@code cpu0}…{@code cpuN}. */
    public static final String COL_CORE = "core";
    /** {@link #CPU_HISTORY_TABLE}: the core's busy share since the previous sweep (float64), 0–100. */
    public static final String COL_PERCENT = "percent";
    /** Shared by both history tables: monotonic micros at the sweep — the time x-axis. */
    public static final String COL_SAMPLE_TIME = "sampleTime";
    /**
     * Both history tables' synthetic single-column key, {@code "<key>@<sampleTime>"}. Deliberately
     * NOT named {@code id}: {@code memory} keys on {@code id} carrying the POOL name, which the
     * client's {@code seriesKey} and the memory gauge's filter column both read.
     */
    public static final String COL_SAMPLE_ID = "sampleId";

    /** The memory history ({@code physical} and {@code swap} pools), one row per pool per sweep. */
    public static final String MEMORY_HISTORY_TABLE = "memory-history";
    /** {@link #MEMORY_HISTORY_TABLE}: the pool name (string), {@code physical} or {@code swap}. */
    public static final String COL_ID = "id";
    /** {@link #MEMORY_HISTORY_TABLE}: the pool's capacity (int64), bytes. */
    public static final String COL_TOTAL_BYTES = "totalBytes";
    /** {@link #MEMORY_HISTORY_TABLE}: {@code totalBytes − availableBytes} (int64), bytes. */
    public static final String COL_USED_BYTES = "usedBytes";
    /** {@link #MEMORY_HISTORY_TABLE}: bytes not in use (int64). */
    public static final String COL_AVAILABLE_BYTES = "availableBytes";
    /** used/total × 100 (float64), {@code 0} when {@code totalBytes ≤ 0} — the gauge feed (#123). */
    public static final String COL_USED_PERCENT = "usedPercent";


    /**
     * How far OSHI's process start time may differ from the JDK's before the two are taken to be
     * describing different processes (millis).
     *
     * Sized to a SCHEDULER TICK, because that is the only difference the two should ever have: both
     * read the same kernel field and may round it to a jiffy. On this build platform they agree
     * exactly — the measurement is an assertion in {@code SystemInfoPluginKillTest}, not a comment.
     *
     * The bound is a real exposure, not just slack, which is why it is this small. It is the width of
     * the window in which a same-user process that takes over the pid between the sweep and the
     * handle resolution could still be mistaken for the sampled one — so it has to be a rounding
     * allowance and nothing more. An earlier 1000ms was 50x wider than the rounding needs, which the
     * MR review caught: the process would have had to be under a second old, and that is a state
     * every process passes through.
     */
    static final long START_TIME_TOLERANCE_MS = 20;

    private static final String PLUGIN_ID = "soliscode.system";
    private static final int DEFAULT_SAMPLE_INTERVAL_MS = 2000;
    private static final int MIN_SAMPLE_INTERVAL_MS = 100;
    /**
     * How much history a history subscription promises to hold. 10 minutes matches the 600-point
     * {@code historyDepth}/{@code maxPoints} the cpu panel already ships at 1 Hz — client and server
     * promising the same window is the coherent pair.
     */
    private static final int DEFAULT_HISTORY_WINDOW_MS = 600_000;
    /** Consecutive sampler failures before health degrades (demo-system-app.md §failure modes). */
    private static final int DEGRADE_AFTER_FAILURES = 3;

    private final Supplier<SystemSampler> samplerFactory;
    private final LongSupplier nanoClock;
    private final LongSupplier microsClock;
    private final Set<SweepSubscription> active = ConcurrentHashMap.newKeySet();

    private @Nullable PluginContext ctx;   // null until init()
    // VOLATILE because `start()` writes it and {@link #execute} reads it from the command thread —
    // subscriptions only ever touch it from the sweep thread, which is why it was not before.
    private volatile @Nullable SystemSampler sampler;   // null until start(), and after stop()
    /**
     * Held across a kill's check-and-signal, and by {@link #stop()} while it disarms.
     *
     * The DOWN check alone only orders SEQUENTIAL calls: a kill could pass it, take its sample, and
     * still signal after a concurrent `stop()` had returned. The guarantee worth having is "once
     * `stop()` returns, no command path can act", and that needs the two to share a section.
     */
    private final Object killLock = new Object();
    private volatile HealthStatus lifecycle = HealthStatus.down("not started");
    private volatile int sampleIntervalMs = DEFAULT_SAMPLE_INTERVAL_MS;
    private volatile int historyWindowMs = DEFAULT_HISTORY_WINDOW_MS;
    /**
     * Whether the IDENTIFYING process columns are published: command line, executable path, working
     * directory. **Default false**, and that default is the design's (demo-system-app.md §Exposure —
     * "the column set is minimized: no command lines, no paths, no environment").
     *
     * <p>The reason that posture exists is worth restating where the switch is: `processes` publishes
     * to any entitled session, and a command line routinely carries secrets — a token or password
     * passed as a flag is visible in argv to anything that can read the process list. The columns are
     * genuinely useful for a detail panel on your own machine, which is why the switch exists at all;
     * they are off unless a deployment says otherwise, which is why it is a switch rather than a
     * decision made once for everyone.
     *
     * <p>Off, the three columns are published EMPTY rather than omitted: a table's schema is its
     * metadata's, so a column that appears and disappears with a config key would make the served
     * schema disagree with the published document.
     */
    private volatile boolean includeCommandLines;
    private volatile int processLimit;
    /** The tenure's monotonic {@code sampleTime} origin: wall-clock micros and nanos at start(). */
    private volatile long baseSampleMicros;
    private volatile long baseSampleNanos;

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
        // `supportedParams` declares what this plugin can be SCOPED by; the host refuses to start a
        // source whose table uses a param not named here, and refuses one whose plugin never overrode
        // the scoped `subscribe` (ADR-0035 §2). `pid` is not entitlement-bearing — it selects which
        // process, not whose data — so `entitlementParams` stays empty.
        return new PluginDescriptor(PLUGIN_ID, Version.of(0, 3, 0), Version.of(0, 3, 0),
                // Both, and the pair is the point: this plugin PUSHES its process and history tables
                // and is DRIVEN for its thread table. Snapshot mode is a property of a table, not of a
                // plugin, and one plugin serving both is the case that settled it (ADR-0035 §4).
                Set.of(Capability.SUBSCRIBE, Capability.SNAPSHOT, Capability.COMMAND), Set.of(), null,
                Set.of(PARAM_PID), Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.sampleIntervalMs = Math.max(MIN_SAMPLE_INTERVAL_MS,
                context.config().getInt("sampleIntervalMs", DEFAULT_SAMPLE_INTERVAL_MS));
        this.includeCommandLines =
                Boolean.parseBoolean(context.config().getString("includeProcessCommandLines", "false"));
        final int window = context.config().getInt("historyWindowMs", DEFAULT_HISTORY_WINDOW_MS);
        // A window below one sweep would age every sample out the tick after it lands, leaving the
        // derived current-value tables permanently empty. Floor it at the interval and say so.
        this.historyWindowMs = Math.max(sampleIntervalMs, window);
        if (window < sampleIntervalMs) {
            context.logger().log(System.Logger.Level.WARNING,
                    "historyWindowMs {0} is below sampleIntervalMs {1} — raised to the interval",
                    window, sampleIntervalMs);
        }
        this.processLimit = Math.max(0, context.config().getInt("processLimit", 0));
    }

    private PluginContext ctx() {
        final PluginContext context = ctx;
        if (context == null) {
            throw new IllegalStateException("system plugin used before init()");
        }
        return context;
    }

    /** The live sampler; a read before start() or after stop() is refused rather than an NPE. */
    private SystemSampler sampler() {
        final SystemSampler current = sampler;
        if (current == null) {
            throw new IllegalStateException("system plugin is not started");
        }
        return current;
    }

    @Override
    public void start() {
        // The one place native code loads (ADR-0024): the OSHI sampler is created only when the host
        // actually starts this source — never at class load, construction, or descriptor().
        sampler = samplerFactory.get();
        // Anchor the tenure's sample clock: wall-clock ONCE, advanced by the monotonic nano clock
        // thereafter, so an NTP step cannot move `sampleTime` backwards (it is half the row key).
        baseSampleMicros = microsClock.getAsLong();
        baseSampleNanos = nanoClock.getAsLong();
        lifecycle = HealthStatus.up();
    }

    @Override
    public void stop() {
        for (final SweepSubscription subscription : active) {
            subscription.close();
        }
        active.clear();
        // The COMMAND path must stop too, not just the subscriptions. A kill arriving after `stop()`
        // would otherwise still find a live sampler and signal a process on behalf of a source the
        // host has shut down.
        synchronized (killLock) {
            sampler = null;
            lifecycle = HealthStatus.down("stopped");
        }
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
            if (severity(local.state()) > severity(worst.state())) {
                worst = local;
            }
        }
        return worst;
    }

    /** UP 0, DEGRADED 1, DOWN 2: the order {@link #health} takes the worst by. */
    private static int severity(final HealthStatus.State state) {
        return switch (state) {
            case UP -> 0;
            case DEGRADED -> 1;
            case DOWN -> 2;
        };
    }

    /**
     * Terminate a process (#155). {@link #KILL_COMMAND_ID} sends SIGTERM, {@link #FORCE_KILL_COMMAND_ID}
     * SIGKILL — <b>on POSIX</b>. On Windows both {@code destroy()} and {@code destroyForcibly()} map to
     * {@code TerminateProcess}, so the two commands are indistinguishable there; the actions say so in
     * their descriptions rather than implying a distinction the platform does not make.
     *
     * <p>Three refusals, all returned as rejects with a reason rather than as silent no-ops, because a
     * bulk kill over a mixed selection makes partial refusal the NORMAL outcome and the user has to be
     * able to see which rows were refused and why:
     *
     * <ol>
     * <li><b>the server itself</b> — killing the JVM would take down the UI reporting the result;
     * <li><b>identity</b> — the live process must still be the one the user selected, by
     *     {@code (pid, startTimeMs)}. See {@link #PARAM_STARTED_AT};
     * <li><b>ownership</b> — only processes owned by the user this JVM runs as.
     * </ol>
     *
     * <p>A TOCTOU window remains between the identity check and the signal: the process can exit and its
     * pid be reused in that gap. It cannot be closed without OS-level process handles, and it is narrowed
     * from the sampler interval to microseconds. Stating it is the honest position; claiming the check
     * removes it would not be.
     *
     * <p>The owner comparison uses this plugin's own sampler rather than
     * {@code ProcessHandle.Info.user()}: one source and one clock for both the identity and the owner,
     * so no rounding or epoch difference between two process APIs can make a correct kill look wrong.
     */
    @Override
    public void execute(final CommandRequest request, final CommandCallback callback) {
        callback.ack();
        final String commandId = request.commandId();
        if (!KILL_COMMAND_ID.equals(commandId) && !FORCE_KILL_COMMAND_ID.equals(commandId)) {
            callback.reject("UNKNOWN_COMMAND", "this source does not service " + commandId, List.of());
            return;
        }
        final Long pid = request.params().getLong(PARAM_PID);
        final Long startedAtMicros = request.params().getLong(PARAM_STARTED_AT);
        if (pid == null) {
            callback.reject("INVALID_PARAMS", "a process id is required",
                    List.of(new FieldError(PARAM_PID, "missing")));
            return;
        }
        if (startedAtMicros == null) {
            // Fail closed. Without the discriminator this is a pid-only kill, which is the defect the
            // parameter exists to prevent — accepting it "just this once" would make the guard optional.
            callback.reject("INVALID_PARAMS", "a process start time is required to identify the process",
                    List.of(new FieldError(PARAM_STARTED_AT, "missing")));
            return;
        }
        if (pid == ProcessHandle.current().pid()) {
            callback.reject("REFUSED", "refusing to kill the server process", List.of());
            return;
        }
        // EVERYTHING from the liveness check to the signal happens under `killLock`, so a concurrent
        // `stop()` either completes before this kill starts or waits for it to finish.
        synchronized (killLock) {
            killLocked(commandId, pid, startedAtMicros, callback);
        }
    }

    /** The kill from the liveness check to the signal; the caller holds {@code killLock}. */
    private void killLocked(final String commandId, final long pid, final long startedAtMicros,
            final CommandCallback callback) {
        if (lifecycle.state() == HealthStatus.State.DOWN) {
            // Not merely "nothing is alive": a stopped source must not act at all.
            callback.reject("UNAVAILABLE", "the system source is not running", List.of());
            return;
        }
        final Optional<ProcessSample> live = liveProcess(pid);
        if (live.isEmpty()) {
            callback.reject("GONE", "process " + pid + " is no longer running", List.of());
            return;
        }
        final ProcessSample sample = live.get();
        // The column is published as micros (`startTimeMs * 1000`), so this compares like with like.
        if (sample.startTimeMs() != startedAtMicros / 1000) {
            callback.reject("GONE", "process " + pid
                    + " has exited and its id has been reused; refusing to kill the new process",
                    List.of());
            return;
        }
        final ProcessHandle handle = signallableHandle(pid, sample, callback);
        if (handle == null) {
            return;
        }
        final boolean forced = FORCE_KILL_COMMAND_ID.equals(commandId);
        final boolean signalled = forced ? handle.destroyForcibly() : handle.destroy();
        if (!signalled) {
            // The OS refused the signal — a permission the owner check could not see (a setuid binary,
            // a protected system process), or the JDK's own start-time guard refusing a pid that was
            // reused after the handle was created. Reported, not swallowed.
            callback.reject("REFUSED", "the operating system refused to signal process " + pid,
                    List.of());
            return;
        }
        callback.result(FieldMap.builder()
                .string("status", "ok")
                .int64(PARAM_PID, pid)
                .string("signal", forced ? "SIGKILL" : "SIGTERM")
                .string("name", sample.name())
                .build());
    }

    /**
     * The handle to signal for the sampled process, or null once a refusal has been sent: the process
     * is gone, the handle is a different process, or it is not ours.
     */
    private static @Nullable ProcessHandle signallableHandle(final long pid, final ProcessSample sample,
            final CommandCallback callback) {
        final Optional<ProcessHandle> handle = ProcessHandle.of(pid);
        if (handle.isEmpty()) {
            callback.reject("GONE", "process " + pid + " is no longer running", List.of());
            return null;
        }
        // The sample and the HANDLE must describe the same process.
        //
        // The caller's checks prove the SAMPLE is the process the user clicked. This proves the handle
        // about to be signalled is that same process — closing the window between the sweep and
        // `ProcessHandle.of`, in which the pid could be reused by another process of this same user
        // (a stranger's is still caught by the ownership check below).
        //
        // Beyond here the JDK closes the race itself: `ProcessHandleImpl` captures the start time when
        // the handle is created and passes it to `destroy0(pid, startTime, force)`, which refuses if
        // it no longer matches. A reuse after this point cannot be signalled.
        //
        // A cross-API comparison, hence a TOLERANCE: OSHI and the JDK read the same kernel field but
        // round differently. `SystemInfoPluginKillTest` pins that they agree on this platform, so a
        // disagreement wide enough to matter fails a test rather than silently refusing every kill.
        final Optional<Instant> handleStart = handle.get().info().startInstant();
        if (handleStart.isEmpty()
                || Math.abs(handleStart.get().toEpochMilli() - sample.startTimeMs())
                        > START_TIME_TOLERANCE_MS) {
            callback.reject("GONE", "process " + pid
                    + " changed identity between listing and signal; refusing", List.of());
            return null;
        }
        // OWNERSHIP is asked of `ProcessHandle` on BOTH sides, not of OSHI — the opposite of the
        // identity check above, and for the same underlying reason. Identity compares against this
        // plugin's own sample because only that shares a clock with the `startTime` column. Ownership
        // compares two answers from one API, because OSHI's user string is formatted per platform
        // (a name here, a domain-qualified name or a numeric uid elsewhere) and comparing it to
        // `user.name` would refuse every kill on the platforms where they disagree.
        //
        // FAIL CLOSED. An earlier version skipped the check when it could not determine the current
        // user, which is exactly backwards: not knowing who you are is a reason to refuse, and it is
        // the privileged JVM that is most likely to be unable to say.
        final Optional<String> owner = handle.get().info().user();
        final Optional<String> me = ProcessHandle.current().info().user();
        if (!ownedByMe(owner, me)) {
            callback.reject("REFUSED", ownerRefusal(pid, owner, me), List.of());
            return null;
        }
        return handle.get();
    }

    /**
     * Why a kill {@link #ownedByMe} refused is refused: an owner that cannot be established on either
     * side, or the other owner. Extracted for the reason {@code ownedByMe} is: the unknown side is the
     * case a developer's machine cannot produce.
     */
    static String ownerRefusal(final long pid, final Optional<String> owner, final Optional<String> me) {
        return owner.isEmpty() || me.isEmpty()
                ? "cannot establish the owner of process " + pid + "; refusing"
                : "process " + pid + " belongs to " + owner.get() + ", not to you";
    }

    /**
     * Whether a process is ours to signal — FAIL CLOSED on either side being unknown.
     *
     * Extracted so the unknown-owner case can be tested at all: on a developer's machine
     * {@code ProcessHandle.info().user()} is always present, so the branch that matters most is the
     * one no end-to-end test on that machine can reach. Not knowing who you are is a reason to
     * refuse, and a privileged JVM is the most likely one to be unable to say.
     */
    static boolean ownedByMe(final Optional<String> owner, final Optional<String> me) {
        return owner.isPresent() && me.isPresent() && owner.get().equals(me.get());
    }

    /**
     * The current sample for one pid, from a listing taken NOW.
     *
     * A first version cached the listing for 200ms so a 25-row fan-out ran one sweep instead of 25.
     * That is the wrong trade for a destructive command and it quietly broke the guarantee this
     * command is built on: the identity check would be up to 200ms stale while the signal went to a
     * freshly resolved handle, so a pid that was reused inside that window would be signalled on the
     * strength of the previous process's sample. A kill pays for its own sweep.
     */
    private Optional<ProcessSample> liveProcess(final long pid) {
        final SystemSampler current = sampler;
        if (current == null) {
            return Optional.empty(); // not started; nothing is known to be alive
        }
        // Redacted like every other read of the sampler. Nothing in the kill path uses the
        // identifying fields today — it needs pid, start time, user and name — but "nothing uses it
        // today" is not an invariant, and this is one line to make it one.
        return redact(current.processes(includeCommandLines)).stream()
                .filter(p -> p.pid() == pid).findFirst();
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        return subscribe(table, SubscriptionRequest.unscoped(), listener);
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        final SweepSubscription subscription = switch (table.tableId()) {
            case PROCESSES_TABLE -> new ProcessesSubscription(listener);
            case CPU_HISTORY_TABLE -> new CpuHistorySubscription(listener);
            case MEMORY_HISTORY_TABLE -> new MemoryHistorySubscription(listener);
            default -> throw new IllegalArgumentException("plugin " + PLUGIN_ID + " serves only '"
                    + PROCESSES_TABLE + "'/'" + CPU_HISTORY_TABLE + "'/'" + MEMORY_HISTORY_TABLE
                    + "', not '" + table.tableId() + "'");
        };
        // Before the first sweep can run: a history subscription resets the long-lived materialized
        // table, because its retention ledger only covers what THIS subscription wrote.
        subscription.onSubscribed();
        final Duration period = Duration.ofMillis(sampleIntervalMs);
        subscription.bind(ctx().scheduler().scheduleAtFixedRate(subscription::sweep, Duration.ZERO, period));
        active.add(subscription);
        return subscription;
    }

    /**
     * The pid a `threads` subscription must carry, or a refusal.
     *
     * <p>A source with no pid has nothing to enumerate — that is the definition of a param (§1) — so
     * this throws rather than defaulting. Defaulting to "every process" would turn a missing value
     * into the single most expensive read this plugin can make, which is the outcome parameterisation
     * exists to prevent. The value is UNTRUSTED (§6): it arrives from a client, so it is range-checked
     * here rather than passed to the OS as given.
     */
    private static long requiredPid(final FieldMap params) {
        final Object raw = params.get(PARAM_PID);
        if (raw == null) {
            throw new IllegalArgumentException("table '" + THREADS_TABLE + "' requires the '"
                    + PARAM_PID + "' param: there is no 'all threads' to fall back to");
        }
        // NOT `Number.longValue()`, which TRUNCATES: 42.9 would become pid 42 — a real process, and
        // not the one anyone named — and NaN would become 0. Range-checking AFTER a truncation checks
        // a value nobody sent. The server already coerces against the declared type, and this checks
        // it again on purpose: a plugin cannot assume its caller validated anything, and the same
        // defect was found in the server's own coercion one slice ago.
        final long pid;
        try {
            pid = raw instanceof final Long value ? value
                    : new java.math.BigDecimal(String.valueOf(raw).trim()).longValueExact();
        } catch (final NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("'" + PARAM_PID + "' is not a whole number: " + raw, e);
        }
        if (pid < 0 || pid > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("'" + PARAM_PID + "' is out of range: " + pid);
        }
        return pid;
    }

    /**
     * The PULL path (ADR-0035 §4): one whole scope, and nothing kept.
     *
     * <p>This replaced a subscription that owned a timer, a map of what it had emitted, and its own
     * patch/delete diff including recycled-tid handling. All of it is now the framework's, which is
     * the point §4 argues: a source that polls internally re-implements polling and diffing and gets
     * them subtly different, while the framework already holds the previous rows and is the only
     * party that can diff without being told how.
     *
     * <p>What is left is one read. No state means no staleness of its own, no timer to leak on close,
     * and nothing to get wrong when two refreshes overlap — the generation that settles that lives
     * with the driver, where it can see both.
     *
     * <p>Never truncated: a process's threads are tens of rows, which is the whole reason `pid` is a
     * param rather than a filter. Saying so explicitly matters, because `truncated` is what tells the
     * framework whether an absent row means "deleted" or "beyond the cut".
     */
    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        if (!THREADS_TABLE.equals(table.tableId())) {
            throw new IllegalArgumentException("plugin " + PLUGIN_ID + " snapshots only '"
                    + THREADS_TABLE + "', not '" + table.tableId() + "'");
        }
        final long pid = requiredPid(request.params());
        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        for (final ThreadSample sample : sampler().threads(pid)) {
            rows.add(Map.entry(RecordKey.of(sample.pid() + ":" + sample.tid()), threadRow(sample)));
        }
        final Iterator<Map.Entry<RecordKey, FieldMap>> iterator = rows.iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return iterator;
            }

            @Override
            public boolean truncated() {
                return false;
            }

            @Override
            public void close() {
                // Nothing held: the rows were read before this was returned.
            }
        };
    }

    /**
     * One thread as a row.
     *
     * <p>Carries `pid` as well as `tid` because the ROW's scope must be derivable from it (§3), and
     * because two processes can hold the same tid — which is also why the key is the pair.
     */
    private static FieldMap threadRow(final ThreadSample sample) {
        return FieldMap.builder()
                .int64(COL_PID, sample.pid())
                .int64(COL_TID, sample.tid())
                .string(COL_NAME, sample.name())
                .string(COL_STATE, sample.state())
                .int64(COL_PRIORITY, sample.priority())
                .int64(COL_KERNEL_TIME_MS, sample.kernelTimeMs())
                .int64(COL_USER_TIME_MS, sample.userTimeMs())
                .int64(COL_UP_TIME_MS, sample.upTimeMs())
                .int64(COL_START_TIME, sample.startTimeMs())
                .build();
    }

    private static SystemSampler createOshiSampler() {
        return new OshiSystemSampler();
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }

    /** The tenure's monotonic sample instant: the wall-clock anchor plus the elapsed nano delta. */
    private long sampleTimeMicros(final long atNanos) {
        return baseSampleMicros + (atNanos - baseSampleNanos) / 1_000L;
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

    /**
     * Blank the identifying columns unless the deployment opted in — ONE place, at the boundary the
     * samples enter through, rather than at each of the two that write them out.
     *
     * <p>The seed builder and the patch differ do not know the rule and must not: a redaction applied
     * at each writer is a redaction that the next writer forgets. Blanked rather than dropped so the
     * served schema keeps matching the published metadata, and blanked on the way IN so nothing
     * downstream — a kill signal's identity check, a future consumer — can read what was suppressed.
     */
    private List<ProcessSample> redact(final List<ProcessSample> samples) {
        if (includeCommandLines) {
            return samples;
        }
        final List<ProcessSample> out = new ArrayList<>(samples.size());
        for (final ProcessSample sample : samples) {
            out.add(new ProcessSample(sample.pid(), sample.name(), sample.user(), sample.state(),
                    sample.kernelTimeMs(), sample.userTimeMs(), sample.upTimeMs(), sample.rssBytes(),
                    sample.threadCount(), sample.startTimeMs(), "", "", "",
                    sample.parentPid(), sample.priority(), sample.virtualBytes(), sample.openFiles()));
        }
        return out;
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
                .string(COL_COMMAND_LINE, sample.commandLine())
                .string(COL_PATH, sample.path())
                .string(COL_WORKING_DIR, sample.workingDirectory())
                .int64(COL_PARENT_PID, sample.parentPid())
                .int64(COL_PRIORITY, sample.priority())
                .int64(COL_VIRTUAL_BYTES, sample.virtualBytes())
                .int64(COL_OPEN_FILES, sample.openFiles())
                .build();
    }

    /** The changed columns between two same-identity samples, or an empty map when nothing changed. */
    private static FieldMap changedProcessFields(final ProcessSample prior, final double priorCpu,
            final ProcessSample current, final double cpu) {
        final FieldMap.Builder patch = FieldMap.builder();
        // `|=` evaluates every diff, so each changed column is put, and in this order.
        boolean changed = diff(patch, COL_NAME, prior.name(), current.name());
        changed |= diff(patch, COL_USER, prior.user(), current.user());
        changed |= diff(patch, COL_STATE, prior.state(), current.state());
        if (Double.compare(priorCpu, cpu) != 0) {
            patch.float64(COL_CPU_PERCENT, cpu);
            changed = true;
        }
        changed |= diff(patch, COL_RSS_BYTES, prior.rssBytes(), current.rssBytes());
        changed |= diff(patch, COL_THREAD_COUNT, prior.threadCount(), current.threadCount());
        // The detail columns are diffed like every other, not assumed static. Most never move for the
        // life of a pid — which is the point, since an unchanged column costs nothing after the seed
        // — but `openFiles` and `virtualBytes` move constantly, and a record view showing a value the
        // list has already corrected would be worse than one showing none.
        changed |= diff(patch, COL_COMMAND_LINE, prior.commandLine(), current.commandLine());
        changed |= diff(patch, COL_PATH, prior.path(), current.path());
        changed |= diff(patch, COL_WORKING_DIR, prior.workingDirectory(), current.workingDirectory());
        changed |= diff(patch, COL_PARENT_PID, prior.parentPid(), current.parentPid());
        changed |= diff(patch, COL_PRIORITY, prior.priority(), current.priority());
        changed |= diff(patch, COL_VIRTUAL_BYTES, prior.virtualBytes(), current.virtualBytes());
        changed |= diff(patch, COL_OPEN_FILES, prior.openFiles(), current.openFiles());
        return changed ? patch.build() : FieldMap.empty();
    }

    /** Put {@code current} in {@code patch} when it differs from {@code prior}; true when it did. */
    private static boolean diff(final FieldMap.Builder patch, final String column, final String prior,
            final String current) {
        if (prior.equals(current)) {
            return false;
        }
        patch.string(column, current);
        return true;
    }

    /** Put {@code current} in {@code patch} when it differs from {@code prior}; true when it did. */
    private static boolean diff(final FieldMap.Builder patch, final String column, final long prior,
            final long current) {
        if (prior == current) {
            return false;
        }
        patch.int64(column, current);
        return true;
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

        /** Called once on the subscribing thread, before the sweep task is scheduled. */
        void onSubscribed() {
            // Nothing by default; a history stream resets the downstream table here.
        }

        final void sweep() {
            if (isClosed()) {
                return;
            }
            doSweep(nanoClock.getAsLong());
        }

        /** Runs one sampler call; a RuntimeException counts toward this subscription's streak. */
        final <T> @Nullable T guarded(final Supplier<T> samplerCall, final String what) {
            try {
                final T result = samplerCall.get();
                failures = 0;
                return result;
            } catch (final RuntimeException e) {
                failures++;
                if (failures >= DEGRADE_AFTER_FAILURES) {
                    local = HealthStatus.degraded(what + " sampling failing: " + e.getMessage());
                }
                ctx().logger().log(System.Logger.Level.WARNING, what + " sweep failed", e);
                return null;
            }
        }

        /** Post-emit bookkeeping: the overrun guard + the measured sweep-cost DEBUG log. */
        final void sweepFinished(final long startNanos, final int items, final String what) {
            final long elapsedMs = (nanoClock.getAsLong() - startNanos) / 1_000_000;
            if (elapsedMs > sampleIntervalMs) {
                local = HealthStatus.degraded(
                        what + " sweep took " + elapsedMs + "ms > " + sampleIntervalMs + "ms");
                ctx().logger().log(System.Logger.Level.WARNING,
                        "{0} sweep overran its interval: {1}ms > {2}ms", what, elapsedMs, sampleIntervalMs);
            } else {
                local = HealthStatus.up();
                ctx().logger().log(System.Logger.Level.DEBUG,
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
            // The null check comes FIRST: `guarded` returns null for a failed sampler, which is the
            // contract that lets a sweep fail without suspending the retention promise. Redacting
            // before checking it turned a handled failure into an NPE inside the scheduler.
            final List<ProcessSample> sampled =
                    guarded(() -> sampler().processes(includeCommandLines), "process");
            if (sampled == null) {
                return;
            }
            final List<ProcessSample> samples = redact(sampled);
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
                cpu.put(sample.pid(), prior != null && prior.sample().startTimeMs() == sample.startTimeMs()
                        ? processCpuPercent(prior.sample(), sample) : 0.0);
            }
            final Map<Long, ProcessSample> kept = applyCap(current, cpu);

            // Pure state first (no listener calls, cannot throw): exited pids drop all state;
            // live-but-evicted pids ADVANCE their counters so their CPU% keeps competing for
            // re-entry (advancing them under a cap is what makes eviction non-sticky).
            tracked.keySet().removeIf(pid -> !current.containsKey(pid));
            for (final ProcessSample sample : current.values()) {
                if (!kept.containsKey(sample.pid())) {
                    tracked.put(sample.pid(), new Tracked(sample, cpuOf(cpu, sample.pid())));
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
                final double sampleCpu = cpuOf(cpu, sample.pid());
                emit(sample, sampleCpu);
                // Advance only after successful delivery so a contained listener failure re-diffs here.
                tracked.put(sample.pid(), new Tracked(sample, sampleCpu));
            }
            firstSweepDone = true;
        }

        /** Deliver one kept pid: a new row, a recycled pid's replacement, or the patch of what changed. */
        private void emit(final ProcessSample sample, final double sampleCpu) {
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
        }

        /** Top-N by CPU% (ties by pid) from the second sweep on; the full sweep before that. */
        private Map<Long, ProcessSample> applyCap(final Map<Long, ProcessSample> current,
                final Map<Long, Double> cpu) {
            if (processLimit <= 0 || !firstSweepDone || current.size() <= processLimit) {
                return current;
            }
            final List<ProcessSample> ranked = new ArrayList<>(current.values());
            ranked.sort(Comparator
                    .comparingDouble((ProcessSample sample) -> cpuOf(cpu, sample.pid())).reversed()
                    .thenComparingLong(ProcessSample::pid));
            final Map<Long, ProcessSample> kept = new LinkedHashMap<>();
            for (final ProcessSample sample : ranked.subList(0, processLimit)) {
                kept.put(sample.pid(), sample);
            }
            return kept;
        }

        /** A pid's CPU% this sweep: {@code apply} puts one for every current pid, and kept is a subset. */
        private static double cpuOf(final Map<Long, Double> cpu, final long pid) {
            return Objects.requireNonNull(cpu.get(pid), "apply() records a CPU% for every pid in the sweep");
        }

        private RecordKey pidKey(final long pid) {
            return RecordKey.of(Long.toString(pid));
        }
    }

    /**
     * A time-series history stream: one full row per sampled key per sweep, never patched, bounded
     * by {@code historyWindowMs}. Owns the three things that make that bound hold — the retention
     * ledger, the unconditional per-tick sweep, and the on-subscribe reset (see the class javadoc).
     */
    private abstract class HistorySubscription extends SweepSubscription {

        /** key (core / pool id) → its live rows by {@code sampleTime}. Only the sweep thread touches it. */
        private final Map<String, NavigableMap<Long, RecordKey>> history = new LinkedHashMap<>();

        HistorySubscription(final SubscriptionListener subscriptionListener) {
            super(subscriptionListener);
        }

        /** Sample and emit one sweep's rows; {@link #forgetUnseen} closes the vanished-key pass. */
        abstract void sample(long startNanos, long sampleTime);

        /**
         * History is adapter-tenure-scoped: the ledger below only covers rows THIS subscription
         * wrote, so anything a previous tenure left in the long-lived materialized table would be
         * unreachable — it could never be enumerated, let alone aged out.
         */
        @Override
        final void onSubscribed() {
            listener.onClear();
        }

        @Override
        final void doSweep(final long startNanos) {
            // The sweep's own start instant, so every row of one sweep shares an x (and the derived
            // `last(by: sampleTime)` sees one sample per key per tick).
            final long sampleTime = sampleTimeMicros(startNanos);
            // UNCONDITIONALLY, and before the sampler call: `sample` returns early when the guarded
            // call fails, so retention written after it would never age anything out — a sampler
            // fault would silently suspend the window the plugin promised.
            expire(sampleTime);
            sample(startNanos, sampleTime);
        }

        /** Record one sample of {@code key}, filing its row for later retention. */
        final void emit(final String key, final long sampleTime, final FieldMap fields) {
            final RecordKey rowKey = RecordKey.of(key + '@' + sampleTime);
            // Ledger BEFORE delivery, unlike the processes stream's advance-on-success: a row that
            // may have been half-delivered must still be reachable by the retention sweep, and a
            // delete of a key that never landed is a downstream no-op. Leaking is the worse failure.
            history.computeIfAbsent(key, k -> new TreeMap<>()).put(sampleTime, rowKey);
            listener.onRecord(rowKey, fields);
        }

        /**
         * Delete every row of every key absent from this sweep. A vanished core/pool must vanish
         * from the DERIVED table immediately, and an aggregate only deletes a group when its last
         * member leaves — so the group has to be emptied, not merely stopped.
         */
        final void forgetUnseen(final Set<String> seen) {
            for (final String key : List.copyOf(history.keySet())) {
                if (!seen.contains(key)) {
                    drop(ledger(key), key);
                }
            }
        }

        /**
         * Age out every row strictly OLDER than the window, across every key. Exclusive at the edge
         * on purpose: a sample exactly {@code historyWindowMs} old is the window's last member, and
         * evicting it would drain a single-member group (a window floored to one interval) to empty
         * for the instant between this delete and the sweep's own row — a delete the derived table
         * would publish.
         */
        private void expire(final long sampleTime) {
            final long cutoff = sampleTime - historyWindowMs * 1_000L;
            for (final String key : List.copyOf(history.keySet())) {
                drop(ledger(key).headMap(cutoff, false), key);
            }
        }

        /** The ledger of a key the caller copied from {@link #history}: drop() removes only its own key. */
        private NavigableMap<Long, RecordKey> ledger(final String key) {
            return Objects.requireNonNull(history.get(key),
                    "a key copied from history is still filed: drop() removes only its own key");
        }

        /**
         * Delete {@code doomed} (a view over the key's ledger) row by row, un-filing each only after
         * its delete lands — a throwing listener leaves the rest filed, so the next sweep retries
         * them rather than leaking them.
         */
        private void drop(final NavigableMap<Long, RecordKey> doomed, final String key) {
            for (final Iterator<RecordKey> rows = doomed.values().iterator(); rows.hasNext();) {
                final RecordKey rowKey = rows.next();
                if (isClosed()) {
                    return;
                }
                listener.onDelete(rowKey);
                rows.remove();
            }
            history.computeIfPresent(key, (k, rows) -> rows.isEmpty() ? null : rows);
        }
    }

    /** The per-core cpu history: one row per core per sweep, carrying that sweep's {@code percent}. */
    private final class CpuHistorySubscription extends HistorySubscription {

        private final Map<String, CpuSample> prior = new HashMap<>();

        CpuHistorySubscription(final SubscriptionListener subscriptionListener) {
            super(subscriptionListener);
        }

        @Override
        void sample(final long startNanos, final long sampleTime) {
            final List<CpuSample> samples = guarded(() -> sampler().cpu(), "cpu");
            if (samples == null) {
                return;
            }
            final Set<String> seen = new LinkedHashSet<>();
            for (final CpuSample sample : samples) {
                if (isClosed()) {
                    return;
                }
                seen.add(sample.core());
                final CpuSample previous = prior.get(sample.core());
                // First sight still reads 0 — the derived dial's awaiting → first-value transition
                // is unchanged by history.
                final double percent = previous == null ? 0.0 : coreCpuPercent(previous, sample);
                emit(sample.core(), sampleTime, FieldMap.builder()
                        .string(COL_SAMPLE_ID, sample.core() + '@' + sampleTime)
                        .string(COL_CORE, sample.core())
                        .float64(COL_PERCENT, percent)
                        .int64(COL_SAMPLE_TIME, sampleTime)
                        .build());
                prior.put(sample.core(), sample);
            }
            prior.keySet().retainAll(seen);   // a core vanished (virtualized hosts): drop its deltas
            forgetUnseen(seen);               // …and its history, so the derived group empties
            sweepFinished(startNanos, samples.size(), "cpu");
        }
    }

    /** The memory history: one row per {@code physical}/{@code swap} pool per sweep. */
    private final class MemoryHistorySubscription extends HistorySubscription {

        MemoryHistorySubscription(final SubscriptionListener subscriptionListener) {
            super(subscriptionListener);
        }

        @Override
        void sample(final long startNanos, final long sampleTime) {
            final List<MemorySample> samples = guarded(() -> sampler().memory(), "memory");
            if (samples == null) {
                return;
            }
            final Set<String> seen = new LinkedHashSet<>();
            for (final MemorySample sample : samples) {
                if (isClosed()) {
                    return;
                }
                seen.add(sample.id());
                final long used = sample.totalBytes() - sample.availableBytes();
                // The degenerate case matches the cpu rule (demo-system-app.md §Slice 2b): a
                // zero-capacity pool (swap on swapless hosts) reads 0%, never NaN.
                final double usedPercent =
                        sample.totalBytes() <= 0 ? 0.0 : used * 100.0 / sample.totalBytes();
                emit(sample.id(), sampleTime, FieldMap.builder()
                        .string(COL_SAMPLE_ID, sample.id() + '@' + sampleTime)
                        .string(COL_ID, sample.id())
                        .int64(COL_TOTAL_BYTES, sample.totalBytes())
                        .int64(COL_USED_BYTES, used)
                        .int64(COL_AVAILABLE_BYTES, sample.availableBytes())
                        .float64(COL_USED_PERCENT, usedPercent)
                        .int64(COL_SAMPLE_TIME, sampleTime)
                        .build());
            }
            // A pool absent from this sweep takes its history with it, exactly as a core does.
            forgetUnseen(seen);
            sweepFinished(startNanos, samples.size(), "memory");
        }
    }

    /** A pid's last successfully-emitted state: the sample and the CPU% computed for it. */
    private record Tracked(ProcessSample sample, double cpuPercent) {
    }
}
