/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

/**
 * A row action offered on a plugin-raised notification (MVP types: {@code open-view}, {@code ack}).
 *
 * @param type   the action kind the client dispatches on; the MVP kinds are {@code open-view} and {@code ack}
 * @param label  the text shown on the action's button
 * @param target what the action applies to: for {@code open-view}, the id of the view to open
 */
public record NotificationAction(String type, String label, String target) {
}
