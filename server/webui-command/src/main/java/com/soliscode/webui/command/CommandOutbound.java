/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

/**
 * The router's session-facing sink (command-router.md): it delivers a command's lifecycle
 * {@link CommandEvent}s back to the originating session. Implementations must be ordered per command and
 * safe to call from any thread (replies and timers fire on different threads).
 */
@FunctionalInterface
public interface CommandOutbound {

    /**
     * Delivers one lifecycle event to the originating session.
     *
     * @param event the event to deliver
     */
    void emit(CommandEvent event);
}
