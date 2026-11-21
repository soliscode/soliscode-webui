/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

/** Notification severity (notification-service.md); maps to the wire {@code Severity} at the edge. */
public enum Severity {
    /** Informational; also what an unknown bus severity name degrades to. */
    INFO,
    /** Something completed successfully. */
    SUCCESS,
    /** Something needs attention but has not failed. */
    WARNING,
    /** Something failed. */
    ERROR,
    /** A failure that needs immediate attention. */
    CRITICAL
}
