package com.soliscode.webui.monolith.notification;

/** Notification severity (notification-service.md); maps to the wire {@code Severity} at the edge. */
public enum Severity {
    INFO,
    SUCCESS,
    WARNING,
    ERROR,
    CRITICAL
}
