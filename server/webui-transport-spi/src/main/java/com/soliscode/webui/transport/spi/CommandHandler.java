/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.function.Consumer;

/**
 * Adapter-side handler for routed commands (transport-spi.md; command-router.md). Registered via
 * {@link Transport#commandServer}; the plugin host implements it by invoking the plugin's
 * {@code execute(cmd, callback)} and emitting exactly one {@link CommandReply} to {@code reply}.
 */
@FunctionalInterface
public interface CommandHandler {

    /**
     * Execute one routed command.
     *
     * @param command the routed command
     * @param reply   the sink to emit exactly one terminal {@link CommandReply} to
     */
    void handle(CommandEnvelope command, Consumer<CommandReply> reply);
}
