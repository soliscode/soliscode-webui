package com.soliscode.webui.monolith.notification;

/** A row action offered on a notification (MVP types: {@code open-view}, {@code ack}). */
public record NotificationAction(String type, String label, String target) {
}
