package com.soliscode.webui.plugin.host.supervise;

import java.lang.System.Logger.Level;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.TableSpec;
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
 */
public final class SourceSupervisor {

    private static final System.Logger LOG = System.getLogger(SourceSupervisor.class.getName());

    private final Supplier<DataSourcePlugin> pluginFactory;
    private final PluginContext context;
    private final List<TableSpec> tables;
    private final Scheduler scheduler;
    private final Clock clock;
    private final RestartPolicy restartPolicy;
    private final TableStatusSink statusSink;
    private final SupervisionConfig config;
    private final String sourceId;

    private SupervisionState state = SupervisionState.NEW;
    private DataSourcePlugin instance;
    private ScheduledHandle healthPoll;
    private boolean closed;

    public SourceSupervisor(final Supplier<DataSourcePlugin> factory, final PluginContext pluginContext,
            final List<TableSpec> tableSpecs, final Scheduler taskScheduler, final Clock wallClock,
            final RestartPolicy policy, final TableStatusSink sink, final SupervisionConfig supervisionConfig) {
        this.pluginFactory = Objects.requireNonNull(factory, "factory");
        this.context = Objects.requireNonNull(pluginContext, "pluginContext");
        this.tables = List.copyOf(Objects.requireNonNull(tableSpecs, "tableSpecs"));
        this.scheduler = Objects.requireNonNull(taskScheduler, "taskScheduler");
        this.clock = Objects.requireNonNull(wallClock, "wallClock");
        this.restartPolicy = Objects.requireNonNull(policy, "policy");
        this.statusSink = Objects.requireNonNull(sink, "sink");
        this.config = Objects.requireNonNull(supervisionConfig, "supervisionConfig");
        this.sourceId = pluginContext.sourceId();
    }

    public String sourceId() {
        return sourceId;
    }

    public synchronized SupervisionState state() {
        return state;
    }

    /** Instantiate, {@code init → start}, and begin health polling. Once only. */
    public synchronized void start() {
        if (closed) {
            throw new IllegalStateException("supervisor for " + sourceId + " is closed");
        }
        if (state != SupervisionState.NEW) {
            throw new IllegalStateException("source " + sourceId + " already started: " + state);
        }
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
        try {
            // Track the instance before start() so a half-started instance is still stopped on failure.
            instance = pluginFactory.get();
            instance.init(context);
            instance.start();
        } catch (final Throwable t) {
            LOG.log(Level.WARNING, () -> "source " + sourceId + " failed to start", t);
            handleFailure("start failed: " + t);
            return;
        }
        // Started, but not yet known healthy: evaluate health now (tables stay STALE until UP). Schedule
        // the periodic poll only if that first evaluation did not already trip a restart.
        evaluateHealth();
        if (state == SupervisionState.RUNNING || state == SupervisionState.DEGRADED) {
            healthPoll = scheduler.scheduleAtFixedRate(
                    this::poll, config.healthPollInterval(), config.healthPollInterval());
        }
    }

    private synchronized void poll() {
        if (closed || (state != SupervisionState.RUNNING && state != SupervisionState.DEGRADED)) {
            return;
        }
        evaluateHealth();
    }

    /** Read {@code health()} once and apply the resulting transition. Caller holds the monitor. */
    private void evaluateHealth() {
        final HealthStatus health;
        try {
            health = instance.health();
        } catch (final Throwable t) {
            handleFailure("health() threw: " + t);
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
        final DataSourcePlugin stopping = instance;
        instance = null;
        if (stopping == null) {
            return;
        }
        scheduler.execute(() -> {
            try {
                stopping.stop();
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

    private static void cancel(final ScheduledHandle handle) {
        if (handle != null) {
            handle.cancel();
        }
    }
}
