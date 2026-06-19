package com.soliscode.webui.datasource.spi;

/** A row action offered on a plugin-raised notification (MVP types: {@code open-view}, {@code ack}). */
public record NotificationAction(String type, String label, String target) {
}
