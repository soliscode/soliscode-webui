/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/** Handle for an active notification subscription; close to stop delivery and release resources. */
public interface NotificationSubscription extends AutoCloseable {

    @Override
    void close();
}
