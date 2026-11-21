/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.NotificationAction;
import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.plugin.host.PluginNotifications;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.BusNotificationAction;
import com.soliscode.webui.transport.spi.NotificationPublisher;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The adapter maps a rate-capped {@code RaisedNotification} to a {@link BusNotification} and publishes it,
 * stamping the id + timestamp adapter-side (issue #52) so an at-least-once redelivery is deduped by id.
 */
class AdapterNotificationSinkTest {

    @Test
    void mapsARaisedNotificationToABusNotificationStampingIdAndTimestamp() {
        final List<BusNotification> published = new ArrayList<>();
        final NotificationPublisher publisher = new NotificationPublisher() {
            @Override
            public void publish(final BusNotification notification) {
                published.add(notification);
            }

            @Override
            public void close() {
            }
        };
        final AdapterNotificationSink sink =
                new AdapterNotificationSink(publisher, () -> "fixed-id", () -> 1000L);

        sink.publish(new PluginNotifications.RaisedNotification("src.x", NotificationSeverity.WARNING,
                "Fill", "AAPL x100", "notification.fill",
                List.of(new NotificationAction("open-panel", "View", "panel.blotter"))));

        assertThat(published).hasSize(1);
        final BusNotification notification = published.get(0);
        assertThat(notification.id()).isEqualTo("fixed-id"); // stamped adapter-side (stable across redelivery)
        assertThat(notification.tsMicros()).isEqualTo(1000L);
        assertThat(notification.sourceId()).isEqualTo("src.x");
        assertThat(notification.severity()).isEqualTo("WARNING"); // the enum NAME, not the SPI type
        assertThat(notification.title()).isEqualTo("Fill");
        assertThat(notification.eventClass()).isEqualTo("notification.fill");
        assertThat(notification.actions()).singleElement()
                .extracting(BusNotificationAction::target).isEqualTo("panel.blotter");
    }
}
