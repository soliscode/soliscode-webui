/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import java.lang.System.Logger.Level;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.call.PluginCall;
import com.soliscode.webui.transport.spi.TableStatus;

/**
 * Supervises one source: drives a single plugin instance through the {@link SupervisionState} machine,
 * polls {@code health()}, restarts on {@code DOWN}/exception under a {@link RestartPolicy} (backoff +
 * failure budget), and publishes table status on every transition (plugin-host.md §Supervision).
 *
 * <p>A (re)started instance stays {@code STALE} until its first {@code health()} actually reports
 * {@code UP} — {@code start()} returning is not "healthy" — so a backend that is still down never shows
 * a false {@code LIVE} and never resets the backoff escalation. {@code DEGRADED} marks tables
 * {@code STALE} but keeps serving (no restart); {@code DOWN} or a thrown health/lifecycle call trips the
 * restart policy — {@code STALE} while restarting, {@code LIVE} on recovery, or {@code ERROR} and parked
 * {@code FAILED} once the budget is spent. The factory yields a fresh instance per (re)start (the host
 * wires {@code discovered::newInstance}).
 *
 * <p>Transitions are serialized on this instance's monitor; the previous instance is stopped
 * fire-and-forget on the {@link Scheduler} (a hung stop is abandoned — its classloader and scheduler
 * are isolated, so leakage is bounded), so no SPI call ever blocks the monitor. Timing runs on the
 * injected {@link Scheduler} and {@link Clock}, making the state machine deterministically testable.
 *
 * <p>An {@link InstanceListener} is notified as each instance enters ({@code onActivate}, after a
 * successful {@code start()}) and leaves service ({@code onDeactivate}, as it is stopped) — the seam the
 * host uses to (re)open ingest subscriptions across the restart cycle. The callbacks run under the
 * transition monitor, like {@code start()}/{@code health()}, and alternate strictly per instance.
 */
public final class SourceSupervisor {

    private static final System.Logger LOG = System.getLogger(SourceSupervisor.class.getName());

    private final Supplier<Plugin> pluginFactory;
    private final PluginContext context;
    private final List<TableSpec> tables;
    private final Scheduler scheduler;
    private final Clock clock;
    private final RestartPolicy restartPolicy;
    private final TableStatusSink statusSink;
    private final InstanceListener instanceListener;
    private final SupervisionConfig config;
    private final String sourceId;

    private SupervisionState state = SupervisionState.NEW;
    private @Nullable Plugin instance;           // null until a (re)start, and once stopped
    private boolean instanceActivated;
    private @Nullable ScheduledHandle healthPoll;   // null unless a started instance is being polled
    private boolean closed;
    // Checked after each (re)start's instance.start() returns: if the reconcile that started this source has
    // since abandoned it (a start that blocked past the deadline and only now returned), the instance is
    // stopped WITHOUT going into service — no onActivate, no health/status publish — so an abandoned
    // generation never becomes externally visible. Default never-cancelled for direct/test callers.
    private BooleanSupplier cancelled = () -> false;

    /**
     * A supervisor with no {@link InstanceListener} (it uses {@link InstanceListener#NOOP}).
     *
     * @param factory           yields a fresh plugin instance per (re)start
     * @param pluginContext     handed to each instance's {@code init}; its source id names this supervisor
     * @param tableSpecs        the source's tables, whose status is published on each transition
     * @param taskScheduler     runs health polls, backoff waits and fire-and-forget stops
     * @param wallClock         the clock failures are recorded against for the restart budget
     * @param policy            this source's own restart policy
     * @param sink              where table status is published
     * @param supervisionConfig the {@code health()} poll cadence
     */
    public SourceSupervisor(final Supplier<Plugin> factory, final PluginContext pluginContext,
            final List<TableSpec> tableSpecs, final Scheduler taskScheduler, final Clock wallClock,
            final RestartPolicy policy, final TableStatusSink sink, final SupervisionConfig supervisionConfig) {
        this(factory, pluginContext, tableSpecs, taskScheduler, wallClock, policy, sink,
                InstanceListener.NOOP, supervisionConfig);
    }

    /**
     * A supervisor in {@link SupervisionState#NEW}; nothing runs until {@link #start()}.
     *
     * @param factory           yields a fresh plugin instance per (re)start
     * @param pluginContext     handed to each instance's {@code init}; its source id names this supervisor
     * @param tableSpecs        the source's tables, whose status is published on each transition
     * @param taskScheduler     runs health polls, backoff waits and fire-and-forget stops
     * @param wallClock         the clock failures are recorded against for the restart budget
     * @param policy            this source's own restart policy
     * @param sink              where table status is published
     * @param listener          told as each instance enters and leaves service
     * @param supervisionConfig the {@code health()} poll cadence
     */
    public SourceSupervisor(final Supplier<Plugin> factory, final PluginContext pluginContext,
            final List<TableSpec> tableSpecs, final Scheduler taskScheduler, final Clock wallClock,
            final RestartPolicy policy, final TableStatusSink sink, final InstanceListener listener,
            final SupervisionConfig supervisionConfig) {
        this.pluginFactory = Objects.requireNonNull(factory, "factory");
        this.context = Objects.requireNonNull(pluginContext, "pluginContext");
        this.tables = List.copyOf(Objects.requireNonNull(tableSpecs, "tableSpecs"));
        this.scheduler = Objects.requireNonNull(taskScheduler, "taskScheduler");
        this.clock = Objects.requireNonNull(wallClock, "wallClock");
        this.restartPolicy = Objects.requireNonNull(policy, "policy");
        this.statusSink = Objects.requireNonNull(sink, "sink");
        this.instanceListener = Objects.requireNonNull(listener, "listener");
        this.config = Objects.requireNonNull(supervisionConfig, "supervisionConfig");
        this.sourceId = pluginContext.sourceId();
    }

    /**
     * The supervised source's id.
     *
     * @return the id from the plugin context
     */
    public String sourceId() {
        return sourceId;
    }

    /**
     * The current state, read under the transition monitor.
     *
     * @return the state as of the last transition
     */
    public synchronized SupervisionState state() {
        return state;
    }

    /** Instantiate, {@code init → start}, and begin health polling. Once only. */
    public synchronized void start() {
        start(() -> false);
    }

    /**
     * As {@link #start()}, but fenced: {@code cancelledSupplier} is consulted after each (re)start's
     * {@code instance.start()} returns. If it reports true — the reconcile that started this source has
     * abandoned it because {@code start()} blocked past the deadline and only now returned — the instance is
     * stopped WITHOUT entering service (no {@code onActivate}, no health/status publish), so an abandoned
     * generation is never externally visible.
     *
     * @param cancelledSupplier answers whether the starting reconcile has abandoned this source
     * @throws IllegalStateException when the supervisor is stopped or already started
     */
    public synchronized void start(final BooleanSupplier cancelledSupplier) {
        if (closed) {
            throw new IllegalStateException("supervisor for " + sourceId + " is closed");
        }
        if (state != SupervisionState.NEW) {
            throw new IllegalStateException("source " + sourceId + " already started: " + state);
        }
        this.cancelled = Objects.requireNonNull(cancelledSupplier, "cancelledSupplier");
        attemptStart();
    }

    /** Stop the instance and cease supervision. Idempotent; the host then drops this supervisor. */
    public synchronized void stop() {
        if (closed) {
            return;
        }
        closed = true;
        cancel(healthPoll);
        healthPoll = null;
        stopInstance();
    }

    private void attemptStart() {
        state = SupervisionState.STARTING;
        final Plugin starting;
        try {
            // Track the instance before start() so a half-started instance is still stopped on failure.
            starting = pluginFactory.get();
            instance = starting;
            PluginCall.run(starting, () -> {
                starting.init(context);
                starting.start();
            });
        } catch (final Throwable t) {
            LOG.log(Level.WARNING, () -> "source " + sourceId + " failed to start", t);
            handleFailure("start failed: " + t);
            return;
        }
        if (cancelled.getAsBoolean()) {
            // Abandoned while start() was blocked (a hung start that only now returned): do NOT put the
            // instance into service — skip onActivate + health/status entirely so the abandoned generation
            // never opens subscriptions/command routing or publishes a stale LIVE. Stop it fire-and-forget
            // (instanceActivated is still false ⇒ no onDeactivate) and park; the host tears the source down.
            LOG.log(Level.INFO, () -> "source " + sourceId + " start abandoned; not entering service");
            stopInstance();
            state = SupervisionState.FAILED;
            return;
        }
        // The instance is in service (capabilities may be invoked) before health is known, so ingest
        // subscriptions open now rather than waiting on the backend to report healthy.
        instanceActivated = true;
        instanceListener.onActivate(starting);
        // Started, but not yet known healthy: evaluate health now (tables stay STALE until UP). Schedule
        // the periodic poll only if that first evaluation did not already trip a restart.
        evaluateHealth(starting);
        if (state == SupervisionState.RUNNING || state == SupervisionState.DEGRADED) {
            healthPoll = scheduler.scheduleAtFixedRate(
                    this::poll, config.healthPollInterval(), config.healthPollInterval());
        }
    }

    private synchronized void poll() {
        if (closed || (state != SupervisionState.RUNNING && state != SupervisionState.DEGRADED)) {
            return;
        }
        evaluateHealth(Objects.requireNonNull(instance, "a RUNNING or DEGRADED supervisor holds its instance:"
                + " handleFailure leaves those states before stopInstance clears it, and stop() sets closed"));
    }

    /** Read {@code health()} once and apply the resulting transition. Caller holds the monitor. */
    private void evaluateHealth(final Plugin asked) {
        final HealthStatus health;
        try {
            health = PluginCall.call(asked, asked::health);
        } catch (final Throwable t) {
            handleFailure("health() threw: " + t);
            return;
        }
        if (health == null) {
            // Plugin code returning what its contract forbids: a failure like a throw, not an NPE out of
            // the host's own state machine. The scheduler contains a throw per run, so before this every
            // poll threw with the source left RUNNING and never restarted, a restart was left STARTING
            // with no poll, and the first start threw into its caller.
            handleFailure("health() returned null");
            return;
        }
        switch (health.state()) {
            case UP -> {
                restartPolicy.onHealthy();
                if (state != SupervisionState.RUNNING) {
                    state = SupervisionState.RUNNING;
                    publishToTables(TableStatus.live());
                }
            }
            case DEGRADED -> {
                if (state != SupervisionState.DEGRADED) {
                    state = SupervisionState.DEGRADED;
                    publishToTables(TableStatus.stale(health.detail()));
                }
            }
            case DOWN -> handleFailure("health DOWN: " + health.detail());
        }
    }

    private void handleFailure(final String reason) {
        if (closed) {
            return;
        }
        cancel(healthPoll);
        healthPoll = null;
        state = SupervisionState.RESTARTING;
        publishToTables(TableStatus.stale(reason));
        stopInstance();
        final RestartPolicy.Decision decision = restartPolicy.onFailure(clock.instant());
        if (decision.shouldRestart()) {
            LOG.log(Level.INFO,
                    () -> "source " + sourceId + " restarting in " + decision.backoff() + " (" + reason + ")");
            scheduler.schedule(this::restart, decision.backoff());
        } else {
            state = SupervisionState.FAILED;
            publishToTables(TableStatus.error("restart budget exhausted: " + reason));
            LOG.log(Level.WARNING, () -> "source " + sourceId + " parked FAILED (" + reason + ")");
        }
    }

    private synchronized void restart() {
        if (closed || state != SupervisionState.RESTARTING) {
            return;
        }
        attemptStart();
    }

    /**
     * Stop the current instance fire-and-forget on the scheduler (its {@code stop()} runs off the
     * monitor, so a hung stop never blocks the state machine — the instance is abandoned, isolation
     * bounding the leak). Caller holds the monitor.
     */
    private void stopInstance() {
        final Plugin stopping = instance;
        instance = null;
        // Tell the host the instance is leaving service before we stop it, so it drops the subscriptions
        // opened on it (they die with its stop()). Only for an instance that was actually activated — a
        // start() that threw is stopped here too, but never went into service.
        if (instanceActivated) {
            instanceActivated = false;
            instanceListener.onDeactivate();
        }
        if (stopping == null) {
            return;
        }
        scheduler.execute(() -> {
            try {
                PluginCall.run(stopping, stopping::stop);
            } catch (final Throwable t) {
                LOG.log(Level.WARNING, () -> "source " + sourceId + " stop() threw; contained", t);
            }
        });
    }

    private void publishToTables(final TableStatus status) {
        for (final TableSpec table : tables) {
            statusSink.publish(table.tableId(), status);
        }
    }

    private static void cancel(final @Nullable ScheduledHandle handle) {
        if (handle != null) {
            handle.cancel();
        }
    }
}
