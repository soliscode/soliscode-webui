package com.soliscode.webui.plugin.host;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import com.soliscode.webui.datasource.spi.NotificationAction;
import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;

/**
 * The host's plugin-notification intake (notification-service.md): stamps the raising source's id and
 * applies a per-source token-bucket rate cap. A flood beyond the cap is not dropped silently — the
 * suppressed count is coalesced into a single summary notification ("N further events from src.x")
 * emitted ahead of the next admitted notification. Admitted/summary notifications go to the {@link Sink}
 * (the monolith wires it to the NotificationService; the bus carries it in the distributed topology).
 */
public final class PluginNotifications {

    /** Where rate-capped, source-stamped notifications are published. */
    @FunctionalInterface
    public interface Sink {
        void publish(RaisedNotification notification);
    }

    /** A source-stamped notification ready for fan-out. */
    public record RaisedNotification(String sourceId, NotificationSeverity severity, String title,
            String body, String eventClass, List<NotificationAction> actions) {
    }

    /** A coalesced-flood summary carries this event class (clients can style/sound it distinctly). */
    public static final String COALESCED_EVENT_CLASS = "notification.coalesced";
    private static final long SECOND_NANOS = 1_000_000_000L;

    private final Sink sink;
    private final int capacity;
    private final double tokensPerNano;
    private final LongSupplier clock;
    private final Map<String, Limiter> limiters = new ConcurrentHashMap<>();

    /** Default: 10 notifications/second per source, burst 10. */
    public PluginNotifications(final Sink notificationSink) {
        this(notificationSink, 10, 10, System::nanoTime);
    }

    public PluginNotifications(final Sink notificationSink, final int perSecond, final int burst,
            final LongSupplier nanoClock) {
        this.sink = notificationSink;
        this.capacity = Math.max(1, burst);
        this.tokensPerNano = Math.max(1, perSecond) / (double) SECOND_NANOS;
        this.clock = nanoClock;
    }

    /** Stamp the source id, rate-cap, and forward (or coalesce) the plugin's notification. */
    public void raise(final String sourceId, final NotificationSpec spec) {
        limiters.computeIfAbsent(sourceId, id -> new Limiter()).admit(sourceId, spec);
    }

    private final class Limiter {
        private double tokens = capacity;
        private long lastNanos = Long.MIN_VALUE;
        private long suppressed;

        synchronized void admit(final String sourceId, final NotificationSpec spec) {
            final long now = clock.getAsLong();
            if (lastNanos != Long.MIN_VALUE && now > lastNanos) {
                tokens = Math.min(capacity, tokens + (now - lastNanos) * tokensPerNano);
            }
            lastNanos = now;
            if (tokens >= 1) {
                tokens -= 1;
                if (suppressed > 0) {
                    sink.publish(summary(sourceId, suppressed));
                    suppressed = 0;
                }
                sink.publish(forward(sourceId, spec));
            } else {
                suppressed++; // coalesced; flushed as a summary on the next admitted notification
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
