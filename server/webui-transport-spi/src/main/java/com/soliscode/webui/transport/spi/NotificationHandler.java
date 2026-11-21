/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * UI-server-side receiver for adapter-published notifications (notification-service.md; issue #52). A UI
 * server wires this to raise the notification into its {@code NotificationService} for entitlement-aware
 * session fan-out. The in-process transport calls it synchronously on the publisher's thread, and Kafka on
 * the subscription's consumer thread; either way implementations must not block it.
 */
@FunctionalInterface
public interface NotificationHandler {

    /**
     * Receive one notification; may be a redelivery of one already received (same {@code id}).
     *
     * @param notification the notification an adapter published
     */
    void onNotification(BusNotification notification);
}
