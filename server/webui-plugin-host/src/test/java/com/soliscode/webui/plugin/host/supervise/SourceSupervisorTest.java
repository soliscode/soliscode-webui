/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceSupervisorTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final TableSpec TABLE = TableSpec.of("table.ctrl", List.of("k"));

    private final ControllablePlugin plugin = new ControllablePlugin();
    private final FakeScheduler scheduler = new FakeScheduler();
    private final MutableClock clock = new MutableClock(T0);
    private final RecordingSink sink = new RecordingSink();

    private SourceSupervisor supervisor() {
        return supervisor(RestartPolicy.withoutJitter(
                Duration.ofSeconds(1), Duration.ofSeconds(60), 5, Duration.ofMinutes(10)),
                SupervisionConfig.defaults());
    }

    private SourceSupervisor supervisor(final RestartPolicy policy, final SupervisionConfig config) {
        final PluginContext ctx = new SimplePluginContext("ctrl", Map.of(), scheduler);
        return new SourceSupervisor(() -> plugin, ctx, List.of(TABLE), scheduler, clock, policy, sink, config);
    }

    private SourceSupervisor supervisor(final InstanceListener listener) {
        final PluginContext ctx = new SimplePluginContext("ctrl", Map.of(), scheduler);
        return new SourceSupervisor(() -> plugin, ctx, List.of(TABLE), scheduler, clock,
                RestartPolicy.withoutJitter(Duration.ofSeconds(1), Duration.ofSeconds(60), 5,
                        Duration.ofMinutes(10)),
                sink, listener, SupervisionConfig.defaults());
    }

    @Test
    void startGoesRunningAndPublishesLive() {
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();
        assertEquals(SupervisionState.RUNNING, supervisor.state());
        assertEquals(1, plugin.starts.get());
        assertEquals(TableStatus.State.LIVE, sink.last.state());
        assertTrue(scheduler.polling());
    }

    @Test
    void degradedMarksStaleAndRecoversToLive() {
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();

        plugin.setHealth(HealthStatus.degraded("source lag"));
        scheduler.firePoll();
        assertEquals(SupervisionState.DEGRADED, supervisor.state());
        assertEquals(TableStatus.State.STALE, sink.last.state());
        assertEquals(0, plugin.stops.get(), "degraded keeps serving — no restart");

        plugin.setHealth(HealthStatus.up());
        scheduler.firePoll();
        assertEquals(SupervisionState.RUNNING, supervisor.state());
        assertEquals(TableStatus.State.LIVE, sink.last.state());
    }

    @Test
    void downHealthRestartsAndRecoversToLive() {
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();

        plugin.setHealth(HealthStatus.down("backend gone"));
        scheduler.firePoll();
        assertEquals(SupervisionState.RESTARTING, supervisor.state());
        assertEquals(TableStatus.State.STALE, sink.last.state());
        assertEquals(1, plugin.stops.get());
        assertFalse(scheduler.polling(), "polling stops while restarting");

        plugin.setHealth(HealthStatus.up());
        scheduler.fireScheduled();
        assertEquals(SupervisionState.RUNNING, supervisor.state());
        assertEquals(2, plugin.starts.get());
        assertEquals(TableStatus.State.LIVE, sink.last.state());
        assertTrue(scheduler.polling());
    }

    @Test
    void healthExceptionIsTreatedAsAFailure() {
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();

        plugin.throwOnHealth(new RuntimeException("kaboom"));
        scheduler.firePoll();
        assertEquals(SupervisionState.RESTARTING, supervisor.state());
        assertEquals(1, plugin.stops.get());
    }

    @Test
    void aNullHealthIsContainedAsAFailure() {
        // A plugin's health() is plugin code: null is a broken answer, handled as a failure. Before, every
        // poll threw (contained per run by the scheduler) and the source stayed RUNNING, never restarted.
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();

        plugin.setHealth(null);
        scheduler.firePoll();
        assertEquals(SupervisionState.RESTARTING, supervisor.state());
        assertEquals(TableStatus.State.STALE, sink.last.state());
        assertEquals(1, plugin.stops.get());
    }

    @Test
    void aNullHealthOnStartIsContainedAsAFailure() {
        plugin.setHealth(null);
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();
        assertEquals(SupervisionState.RESTARTING, supervisor.state());
        assertEquals(1, plugin.stops.get());
        assertFalse(scheduler.polling(), "no periodic poll for an instance that never answered");
    }

    @Test
    void aFailedStartIsStoppedAndRetried() {
        final SourceSupervisor supervisor = supervisor();
        plugin.failStartOnce();
        supervisor.start();
        assertEquals(SupervisionState.RESTARTING, supervisor.state());
        assertEquals(1, plugin.stops.get(), "the half-started instance is stopped");

        scheduler.fireScheduled();
        assertEquals(SupervisionState.RUNNING, supervisor.state());
        assertEquals(1, plugin.starts.get(), "first start threw; the retry succeeded");
    }

    @Test
    void budgetExhaustionParksFailedWithError() {
        final SourceSupervisor supervisor = supervisor(RestartPolicy.withoutJitter(
                Duration.ofSeconds(1), Duration.ofSeconds(60), 1, Duration.ofMinutes(10)),
                SupervisionConfig.defaults());
        supervisor.start();
        plugin.setHealth(HealthStatus.down("gone"));

        scheduler.firePoll();          // 1st failure — within budget, restart scheduled
        assertEquals(SupervisionState.RESTARTING, supervisor.state());
        // The restart starts, but its first health check is still DOWN — a 2nd failure spends the budget
        // and parks FAILED (the source never shows a false LIVE in between).
        scheduler.fireScheduled();
        assertEquals(SupervisionState.FAILED, supervisor.state());
        assertEquals(TableStatus.State.ERROR, sink.last.state());
        assertFalse(scheduler.polling());
    }

    @Test
    void errorFromHealthIsContainedAsAFailure() {
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();

        plugin.throwOnHealth(new AssertionError("boom"));
        scheduler.firePoll();
        assertEquals(SupervisionState.RESTARTING, supervisor.state(), "an Error is contained, not escaped");
    }

    @Test
    void stopIsIdempotentAndStopsTheInstance() {
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();

        supervisor.stop();
        assertEquals(1, plugin.stops.get());
        assertFalse(scheduler.polling());

        supervisor.stop();
        assertEquals(1, plugin.stops.get(), "idempotent");
        assertThrows(IllegalStateException.class, supervisor::start);
    }

    @Test
    void aHungStopDoesNotBlockTheSupervisor() {
        final SourceSupervisor supervisor = supervisor();
        supervisor.start();

        scheduler.dropStopTasks();     // the fire-and-forget stop() task never runs (a hung stop)
        supervisor.stop();             // returns immediately — the instance is abandoned, not waited on
        assertEquals(0, plugin.stops.get(), "the stop never completed — it was abandoned");
        assertThrows(IllegalStateException.class, supervisor::start, "still closed after abandoning");
    }

    @Test
    void activatesInstanceOnStartAndDeactivatesOnStop() {
        final RecordingListener listener = new RecordingListener();
        final SourceSupervisor supervisor = supervisor(listener);

        supervisor.start();
        assertEquals(List.<DataSourcePlugin>of(plugin), listener.activated, "the started instance is activated");
        assertEquals(0, listener.deactivations);

        supervisor.stop();
        assertEquals(1, listener.deactivations, "stopping the active instance deactivates it once");
    }

    @Test
    void aStartThatNeverReachedServiceIsNotDeactivated() {
        final RecordingListener listener = new RecordingListener();
        final SourceSupervisor supervisor = supervisor(listener);
        plugin.failStartOnce();

        supervisor.start();   // start() throws → stopped, but the instance never went into service
        assertTrue(listener.activated.isEmpty(), "a failed start does not activate");
        assertEquals(0, listener.deactivations, "and so is not deactivated");
    }

    @Test
    void restartActivatesAFreshInstanceAfterDeactivatingTheFailedOne() {
        final List<ControllablePlugin> instances = new ArrayList<>();
        final Supplier<Plugin> factory = () -> {
            final ControllablePlugin fresh = new ControllablePlugin();
            instances.add(fresh);
            return fresh;
        };
        final RecordingListener listener = new RecordingListener();
        final PluginContext ctx = new SimplePluginContext("ctrl", Map.of(), scheduler);
        final SourceSupervisor supervisor = new SourceSupervisor(factory, ctx, List.of(TABLE), scheduler, clock,
                RestartPolicy.withoutJitter(Duration.ofSeconds(1), Duration.ofSeconds(60), 5,
                        Duration.ofMinutes(10)),
                sink, listener, SupervisionConfig.defaults());

        supervisor.start();
        assertSame(instances.get(0), listener.activated.get(0), "the first instance is activated");

        instances.get(0).setHealth(HealthStatus.down("gone"));
        scheduler.firePoll();
        assertEquals(1, listener.deactivations, "the failed instance is deactivated before restart");

        scheduler.fireScheduled();   // restart builds a fresh instance, healthy by default
        assertEquals(SupervisionState.RUNNING, supervisor.state());
        assertEquals(2, listener.activated.size());
        assertSame(instances.get(1), listener.activated.get(1), "the fresh instance is re-activated");
    }

    private static final class RecordingSink implements TableStatusSink {
        private TableStatus last;

        @Override
        public void publish(final String tableId, final TableStatus status) {
            last = status;
        }
    }

    private static final class RecordingListener implements InstanceListener {
        private final List<Plugin> activated = new ArrayList<>();
        private int deactivations;

        @Override
        public void onActivate(final Plugin instance) {
            activated.add(instance);
        }

        @Override
        public void onDeactivate() {
            deactivations++;
        }
    }
}
