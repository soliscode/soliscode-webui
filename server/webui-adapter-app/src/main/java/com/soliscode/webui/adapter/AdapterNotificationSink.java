/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.soliscode.webui.plugin.host.PluginNotifications;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.BusNotificationAction;
import com.soliscode.webui.transport.spi.NotificationPublisher;

/**
 * The adapter's plugin-notification sink (issue #52): maps each rate-capped {@code RaisedNotification} the
 * plugin host emits to a {@link BusNotification} and publishes it to the UI tier over the transport. The
 * {@code id} + {@code tsMicros} are stamped HERE (adapter side) so an at-least-once redelivery carries the
 * same id and the client dedupes on it; the per-source rate-cap/coalescing already happened upstream in
 * {@link PluginNotifications}, so the bus carries only admitted notifications + coalesced summaries.
 */
final class AdapterNotificationSink implements PluginNotifications.Sink {

    private final NotificationPublisher publisher;
    private final Supplier<String> idSource;
    private final LongSupplier clockMicros;

    AdapterNotificationSink(final NotificationPublisher notificationPublisher) {
        this(notificationPublisher, () -> UUID.randomUUID().toString(),
                () -> System.currentTimeMillis() * 1000L);
    }

    /** Id + clock injectable for deterministic tests. */
    AdapterNotificationSink(final NotificationPublisher notificationPublisher,
            final Supplier<String> idSupplier, final LongSupplier microClock) {
        this.publisher = notificationPublisher;
        this.idSource = idSupplier;
        this.clockMicros = microClock;
    }

    @Override
    public void publish(final PluginNotifications.RaisedNotification raised) {
        final List<BusNotificationAction> actions = raised.actions().stream()
                .map(action -> new BusNotificationAction(action.type(), action.label(), action.target()))
                .toList();
        publisher.publish(new BusNotification(idSource.get(), raised.sourceId(),
                raised.severity().name(), raised.title(), raised.body(), raised.eventClass(), actions,
                clockMicros.getAsLong()));
    }
}
