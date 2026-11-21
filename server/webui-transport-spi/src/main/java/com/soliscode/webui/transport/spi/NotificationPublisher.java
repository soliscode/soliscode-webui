/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * Adapter-side publisher for the adapter→UI notification stream (notification-service.md; issue #52). Fed
 * by the plugin host's {@code PluginNotifications.Sink} AFTER per-source rate-capping/coalescing, so the
 * bus carries only admitted notifications + coalesced summaries. Thread-safe: {@link #publish} may be
 * called concurrently. Delivery is at-least-once toward the broker; a pre-ack adapter crash can lose an
 * in-flight notification (accepted — notifications are informative and reconnect backfill heals it).
 */
public interface NotificationPublisher extends AutoCloseable {

    /**
     * Publish a notification to the UI tier (already source-stamped, id + tsMicros set by the caller).
     *
     * @param notification the notification to publish
     */
    void publish(BusNotification notification);

    @Override
    void close();
}
