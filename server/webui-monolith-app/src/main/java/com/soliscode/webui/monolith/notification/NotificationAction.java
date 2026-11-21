/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

/**
 * A row action offered on a notification (MVP types: {@code open-view}, {@code ack}).
 *
 * @param type   the action kind, {@code open-view} or {@code ack}
 * @param label  the text the client shows for the action
 * @param target what the action acts on: the view id for {@code open-view}
 */
public record NotificationAction(String type, String label, String target) {
}
