/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * One actionable button on a bus notification (notification-service.md). Mirrors the datasource-SPI
 * {@code NotificationAction} shape without depending on it, keeping the transport schema self-contained.
 *
 * @param type  the action type (e.g. {@code open-panel}, {@code command})
 * @param label the button label
 * @param target the action target (a panel id, command id, …)
 */
public record BusNotificationAction(String type, String label, String target) {
}
