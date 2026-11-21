/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.lang.System.Logger.Level;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.datasource.spi.NotificationAction;
import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;

/**
 * The host's plugin-notification intake (notification-service.md): stamps the raising source's id and
 * applies a per-source token-bucket rate cap. A flood beyond the cap is not dropped silently — the
 * suppressed count is coalesced into a single summary notification ("N further events from src.x").
 * The summary is flushed ahead of the next admitted notification AND by a periodic flush, so a flood
 * that simply stops still gets summarized within a bounded window. Admitted/summary notifications go to
 * the {@link Sink} (the monolith wires it to the NotificationService; the bus carries it when distributed).
 */
public final class PluginNotifications implements AutoCloseable {

    /** Where rate-capped, source-stamped notifications are published. */
    @FunctionalInterface
    public interface Sink {
        /**
         * Publishes one admitted notification or one coalesced summary. Called synchronously from
         * {@link PluginNotifications#raise}, {@link PluginNotifications#flush()} or the periodic flush
         * thread, with that source's limiter held.
         *
         * @param notification the source-stamped notification
         */
        void publish(RaisedNotification notification);
    }

    /**
     * A source-stamped notification ready for fan-out.
     *
     * @param sourceId   the source that raised it, stamped by the host (a plugin cannot choose it)
     * @param severity   the plugin's severity; {@code WARNING} for a coalesced summary
     * @param title      the plugin's title, or "N further events from {@code sourceId}" for a summary
     * @param body       the plugin's body; empty for a summary
     * @param eventClass the plugin's event class, or {@link PluginNotifications#COALESCED_EVENT_CLASS} for a summary
     * @param actions    the plugin's actions; none for a summary
     */
    public record RaisedNotification(String sourceId, NotificationSeverity severity, String title,
            String body, String eventClass, List<NotificationAction> actions) {
    }

    /** A coalesced-flood summary carries this event class (clients can style/sound it distinctly). */
    public static final String COALESCED_EVENT_CLASS = "notification.coalesced";
    /** Default per-source budget: 10 notifications/second, burst 10; trailing summaries flushed every 1s. */
    public static final long DEFAULT_FLUSH_INTERVAL_MS = 1000;

    private static final System.Logger LOG = System.getLogger(PluginNotifications.class.getName());
    private static final long SECOND_NANOS = 1_000_000_000L;

    private final Sink sink;
    private final int capacity;
    private final double tokensPerNano;
    private final LongSupplier clock;
    // Both null when the periodic flush is disabled (flushIntervalMs <= 0).
    private final @Nullable ScheduledExecutorService flusher;
    private final @Nullable ScheduledFuture<?> flushTask;
    private final Map<String, Limiter> limiters = new ConcurrentHashMap<>();

    /**
     * The default budget: 10 notifications/second per source, burst 10, a trailing flush every
     * {@link #DEFAULT_FLUSH_INTERVAL_MS} ms on a daemon thread.
     *
     * @param notificationSink where admitted notifications and summaries go
     */
    public PluginNotifications(final Sink notificationSink) {
        this(notificationSink, 10, 10, System::nanoTime, DEFAULT_FLUSH_INTERVAL_MS);
    }

    /**
     * {@code flushIntervalMs <= 0} disables the periodic flush (then call {@link #flush()} directly).
     *
     * @param notificationSink where admitted notifications and summaries go
     * @param perSecond        the per-source refill rate, notifications/second; values below 1 count as 1
     * @param burst            the per-source bucket size; values below 1 count as 1
     * @param nanoClock        the monotonic clock, in nanoseconds, the buckets refill against
     * @param flushIntervalMs  the periodic flush delay in milliseconds, or {@code <= 0} for none
     */
    public PluginNotifications(final Sink notificationSink, final int perSecond, final int burst,
            final LongSupplier nanoClock, final long flushIntervalMs) {
        this.sink = notificationSink;
        this.capacity = Math.max(1, burst);
        this.tokensPerNano = Math.max(1, perSecond) / (double) SECOND_NANOS;
        this.clock = nanoClock;
        if (flushIntervalMs > 0) {
            this.flusher = Executors.newSingleThreadScheduledExecutor(r -> {
                final Thread t = new Thread(r, "plugin-notification-flush");
                t.setDaemon(true);
                return t;
            });
            this.flushTask = this.flusher.scheduleWithFixedDelay(this::periodicFlush, flushIntervalMs,
                    flushIntervalMs, TimeUnit.MILLISECONDS);
        } else {
            this.flusher = null;
            this.flushTask = null;
        }
    }

    /**
     * Stamp the source id, rate-cap, and forward (or coalesce) the plugin's notification.
     *
     * @param sourceId the source that raised it; each source has its own bucket
     * @param spec     what the plugin raised
     */
    public void raise(final String sourceId, final NotificationSpec spec) {
        limiters.computeIfAbsent(sourceId, Limiter::new).admit(spec);
    }

    /** Emit any pending coalesced summaries (so a flood that stopped is still reported). */
    public void flush() {
        for (final Limiter limiter : limiters.values()) {
            limiter.flush();
        }
    }

    /**
     * The timer's flush, which contains a throw per source. A periodic task that throws is cancelled and
     * its exception kept in a future nobody reads, so one failing {@link Sink#publish} would otherwise end
     * every later trailing summary, silently. Logged; the other sources still flush in this tick, and the
     * failed summary stays pending, so the next tick tries again.
     */
    void periodicFlush() {
        for (final Limiter limiter : limiters.values()) {
            try {
                limiter.flush();
            } catch (final RuntimeException e) {
                LOG.log(Level.WARNING, "plugin notification flush threw; the periodic flush continues", e);
            }
        }
    }

    @Override
    public void close() {
        if (flushTask != null) {
            flushTask.cancel(false);
        }
        if (flusher != null) {
            flusher.shutdownNow();
        }
    }

    private final class Limiter {
        private final String sourceId;
        private double tokens = capacity;
        private long lastNanos = Long.MIN_VALUE;
        private long suppressed;

        Limiter(final String id) {
            this.sourceId = id;
        }

        synchronized void admit(final NotificationSpec spec) {
            final long now = clock.getAsLong();
            if (lastNanos != Long.MIN_VALUE && now > lastNanos) {
                tokens = Math.min(capacity, tokens + (now - lastNanos) * tokensPerNano);
            }
            lastNanos = now;
            if (tokens >= 1) {
                tokens -= 1;
                flushSuppressed();
                sink.publish(forward(sourceId, spec));
            } else {
                suppressed++; // coalesced; flushed as a summary on the next admit or the periodic flush
            }
        }

        synchronized void flush() {
            flushSuppressed();
        }

        private void flushSuppressed() {
            if (suppressed > 0) {
                sink.publish(summary(sourceId, suppressed));
                suppressed = 0;
            }
        }
    }

    private static RaisedNotification forward(final String sourceId, final NotificationSpec spec) {
        return new RaisedNotification(sourceId, spec.severity(), spec.title(), spec.body(),
                spec.eventClass(), spec.actions());
    }

    private static RaisedNotification summary(final String sourceId, final long suppressed) {
        return new RaisedNotification(sourceId, NotificationSeverity.WARNING,
                suppressed + " further events from " + sourceId, "", COALESCED_EVENT_CLASS, List.of());
    }
}
