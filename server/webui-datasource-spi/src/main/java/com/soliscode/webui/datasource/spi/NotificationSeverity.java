/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

/** Severity of a plugin-raised notification (plugin-spi.md; notification-service.md). */
public enum NotificationSeverity {
    /** Informational; nothing needs doing. */
    INFO,
    /** Something the user asked for completed. */
    SUCCESS,
    /** Something may need attention. */
    WARNING,
    /** Something failed. */
    ERROR,
    /** A failure that needs attention now; the most severe level. */
    CRITICAL
}
