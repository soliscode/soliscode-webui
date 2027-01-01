/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.repository.NotificationHistoryRepository;
import com.soliscode.webui.repository.NotificationRecord;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The {@link NotificationHistory} adapter over the {@link NotificationHistoryRepository} SPI
 * (notification-service.md §Persistence, #51). {@link #persist} expands the event's audience into its
 * principal rows (ALL → one empty-principal row; Roles → one per role; Users → one per user), serializes
 * the payload once, and enqueues into a bounded buffer — it never backpressures {@code raise()}; on a
 * full buffer rows are counted into {@code notification.history.dropped{reason=overflow}} and lost
 * (Q4-style observable loss, same discipline as {@code AsyncAuditSink}). A single drainer virtual
 * thread writes rows through; a failed write counts {@code reason=sink_error}. A scheduler runs the
 * retention age sweep daily (and once at startup); the per-principal count trim rides the
 * repository's append path.
 *
 * <p>{@link #recent} is a synchronous read on the caller's (virtual) thread behind a <em>drain
 * barrier</em>: it waits (bounded) until every row accepted before the call has been written, so a
 * {@code NOTIFICATION_GAP} → {@code NOTIFICATIONS_GET} round-trip cannot heal against history that is
 * missing the very event whose drop raised the gap — serving that read would end the overflow episode
 * on stale data (#51 heal-consistency; the Codex !294 finding).
 *
 * <p>Lifecycle gate (the {@code AsyncAuditSink} discipline): {@code inFlight} counts {@link #persist}
 * calls between joining and finishing their offers; a writer increments BEFORE re-checking
 * {@code closed}, so any writer that gets past the check is observed by the drainer's exit condition
 * ({@code closed && inFlight == 0 && buffer.isEmpty()}) — the drainer, not {@link #close}, owns
 * quiescence, no in-flight append is ever interrupted, and {@code written + dropped == offered} holds
 * through shutdown.
 */
public final class AsyncNotificationHistory implements NotificationHistory, AutoCloseable {

    /** Default bounded buffer: a pathology bound, not a load bound (notifications are low-rate). */
    public static final int DEFAULT_CAPACITY = 4096;
    /** Default age retention (notification-service.md: 7 days). */
    public static final Duration DEFAULT_RETENTION = Duration.ofDays(7);
    /** Bound on the read-side drain barrier: past this, serve the (best-effort) read anyway. */
    private static final Duration BARRIER_TIMEOUT = Duration.ofSeconds(2);

    private static final Logger LOG = LoggerFactory.getLogger(AsyncNotificationHistory.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final NotificationHistoryRepository repository;
    private final BlockingQueue<NotificationRecord> buffer;
    private final Counter droppedOverflow;
    private final Counter droppedSinkError;
    private final Counter droppedShutdown;
    private final long retentionMicros;
    private final Thread drainer;
    private final ScheduledExecutorService sweeper;
    // Drain-barrier watermarks: rows accepted into the buffer vs rows the drainer has resolved
    // (written or counted as sink_error). FIFO buffer + single drainer make them comparable.
    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong resolved = new AtomicLong();
    // Lifecycle gate: see the class javadoc. `inFlight` writers joined but not yet done offering.
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile boolean closed;

    /**
     * A history with the default buffer ({@link #DEFAULT_CAPACITY}) and retention
     * ({@link #DEFAULT_RETENTION}); starts the drainer and the daily sweep at once.
     *
     * @param historyRepository where rows are written, read and swept
     * @param registry          where the drop counters and the buffer-depth gauge are registered
     */
    public AsyncNotificationHistory(final NotificationHistoryRepository historyRepository,
            final MeterRegistry registry) {
        this(historyRepository, registry, DEFAULT_CAPACITY, DEFAULT_RETENTION);
    }

    /**
     * A history with the given buffer and retention; starts the drainer and the daily sweep at once.
     *
     * @param historyRepository where rows are written, read and swept
     * @param registry          where the drop counters and the buffer-depth gauge are registered
     * @param capacity          the bounded buffer's size, in rows; a row offered past it is dropped and counted
     * @param retention         how long a row is kept before the age sweep deletes it
     */
    public AsyncNotificationHistory(final NotificationHistoryRepository historyRepository,
            final MeterRegistry registry, final int capacity, final Duration retention) {
        this.repository = historyRepository;
        this.buffer = new ArrayBlockingQueue<>(capacity);
        this.droppedOverflow = registry.counter(
                Metrics.NOTIFICATION_HISTORY_DROPPED, Metrics.TAG_REASON, Metrics.REASON_OVERFLOW);
        this.droppedSinkError = registry.counter(
                Metrics.NOTIFICATION_HISTORY_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SINK_ERROR);
        this.droppedShutdown = registry.counter(
                Metrics.NOTIFICATION_HISTORY_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SHUTDOWN);
        Gauge.builder(Metrics.NOTIFICATION_HISTORY_BUFFER_DEPTH, buffer, BlockingQueue::size)
                .register(registry);
        this.retentionMicros = retention.toNanos() / 1000L;
        this.drainer = Thread.ofVirtual().name("notification-history-writer").start(this::drain);
        this.sweeper = Executors.newSingleThreadScheduledExecutor(
                task -> Thread.ofVirtual().name("notification-history-sweep").unstarted(task));
        scheduleSweep();
    }

    // The ScheduledFuture is deliberately dropped: sweepNow() catches and logs every RuntimeException, so
    // nothing but an Error can complete it exceptionally, and close() ends it with shutdownNow().
    @SuppressWarnings("FutureReturnValueIgnored")
    private void scheduleSweep() {
        sweeper.scheduleAtFixedRate(this::sweepNow, 0, 1, TimeUnit.DAYS);
    }

    @Override
    public void persist(final NotificationEvent event) {
        final String json;
        try {
            json = MAPPER.writeValueAsString(StoredEvent.from(event));
        } catch (final JsonProcessingException e) {
            droppedSinkError.increment();
            LOG.warn("notification history serialization failed: id={}", event.id(), e);
            return;
        }
        for (final NotificationRecord row : expand(event, json)) {
            inFlight.incrementAndGet(); // BEFORE the closed re-check: the drainer's exit observes us
            try {
                if (closed) {
                    droppedShutdown.increment(); // graceful-stop artefact, alerted separately
                } else if (buffer.offer(row)) {
                    accepted.incrementAndGet();
                } else {
                    droppedOverflow.increment(); // bounded + observable, never backpressure raise()
                }
            } finally {
                inFlight.decrementAndGet();
            }
        }
    }

    @Override
    public List<NotificationEvent> recent(final String userId, final Set<String> roles, final String appId,
            final int limit) {
        awaitDrained(accepted.get()); // heal-consistency barrier: see the class javadoc
        final List<NotificationEvent> events = new ArrayList<>();
        for (final NotificationRecord row : repository.recentFor(userId, roles, appId, limit)) {
            try {
                events.add(MAPPER.readValue(row.eventJson(), StoredEvent.class).toEvent(row));
            } catch (final JsonProcessingException e) {
                LOG.warn("skipping unreadable notification-history row: id={}", row.id(), e);
            }
        }
        return events;
    }

    /** Runs the age sweep now (also the scheduler's task; package-visible as the test seam). */
    void sweepNow() {
        try {
            final long cutoff = System.currentTimeMillis() * 1000L - retentionMicros;
            final int removed = repository.deleteOlderThan(cutoff);
            if (removed > 0) {
                LOG.debug("notification history sweep removed {} rows", removed);
            }
        } catch (final RuntimeException e) {
            LOG.warn("notification history sweep failed", e);
        }
    }

    @Override
    public void close() {
        closed = true;
        sweeper.shutdownNow();
        // No interrupt: the drainer owns quiescence (it exits once in-flight writers are done and the
        // buffer is empty), so an in-flight repository append is never aborted mid-write. The interrupt
        // is a last resort if the backend wedges past the join bound.
        try {
            drainer.join(Duration.ofSeconds(10));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (drainer.isAlive()) {
            drainer.interrupt();
        }
    }

    private void drain() {
        while (true) {
            final NotificationRecord row;
            try {
                row = buffer.poll(50, TimeUnit.MILLISECONDS);
            } catch (final InterruptedException e) {
                return; // last-resort interrupt from close(): the backend wedged, give up
            }
            if (row != null) {
                write(row);
                resolved.incrementAndGet();
            } else if (closed && inFlight.get() == 0 && buffer.isEmpty()) {
                // Order matters: inFlight==0 first — any writer past the closed check has finished its
                // offer, so a final isEmpty() after that observes every row that will ever arrive.
                return;
            }
        }
    }

    private void awaitDrained(final long target) {
        final long deadline = System.nanoTime() + BARRIER_TIMEOUT.toNanos();
        while (resolved.get() < target) {
            if (System.nanoTime() > deadline) {
                LOG.warn("notification history drain barrier timed out; serving a best-effort read");
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private void write(final NotificationRecord row) {
        try {
            repository.append(row);
        } catch (final RuntimeException e) {
            droppedSinkError.increment();
            LOG.warn("notification history write failed: id={}", row.id(), e);
        }
    }

    private static List<NotificationRecord> expand(final NotificationEvent event, final String json) {
        final List<NotificationRecord> rows = new ArrayList<>();
        switch (event.audience()) {
            case Audience.All _ ->
                    rows.add(new NotificationRecord(event.id(), "", "", event.appId(), json, event.tsMicros()));
            case Audience.Roles roles -> {
                for (final String role : roles.roles()) {
                    rows.add(new NotificationRecord(event.id(), "", role, event.appId(), json,
                            event.tsMicros()));
                }
            }
            case Audience.Users users -> {
                for (final String userId : users.userIds()) {
                    rows.add(new NotificationRecord(event.id(), userId, "", event.appId(), json,
                            event.tsMicros()));
                }
            }
            case Audience.Session _ -> throw new IllegalArgumentException(
                    "session-audience events are ephemeral and never persisted");
        }
        return rows;
    }

    /** The persisted payload shape: exactly the NOTIFICATION frame fields (id/app/ts ride the row). */
    record StoredEvent(String severity, String title, String body, String eventClass,
            List<StoredAction> actions) {

        static StoredEvent from(final NotificationEvent event) {
            final List<StoredAction> stored = event.actions().stream()
                    .map(action -> new StoredAction(action.type(), action.label(), action.target()))
                    .toList();
            return new StoredEvent(event.severity().name(), event.title(), event.body(),
                    event.eventClass(), stored);
        }

        NotificationEvent toEvent(final NotificationRecord row) {
            final List<NotificationAction> restored = (actions == null ? List.<StoredAction>of() : actions)
                    .stream()
                    .map(action -> new NotificationAction(action.type(), action.label(), action.target()))
                    .toList();
            return new NotificationEvent(row.id(), parseSeverity(severity), title, body, eventClass,
                    Audience.all(), restored, row.serverTsMicros(), row.appId());
        }

        private static Severity parseSeverity(final @Nullable String name) {
            if (name == null) {
                return Severity.INFO; // a row with no severity
            }
            try {
                return Severity.valueOf(name);
            } catch (final IllegalArgumentException unknown) {
                return Severity.INFO; // a newer producer's severity degrades, matching the client rule
            }
        }
    }

    record StoredAction(String type, String label, String target) {
    }
}
