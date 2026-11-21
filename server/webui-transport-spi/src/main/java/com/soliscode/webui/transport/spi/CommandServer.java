/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * Handle for a registered command handler for an adapter group (transport-spi.md). The adapter registers
 * a {@link CommandHandler} via {@link Transport#commandServer}; closing this handle stops serving
 * commands for that group. Idempotent.
 */
public interface CommandServer extends AutoCloseable {

    @Override
    void close();
}
