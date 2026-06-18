package com.soliscode.webui.command;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A decoded COMMAND submission from a session (command-router.md): the command stream id, the client's
 * per-session correlation, the command id, and the bound parameters.
 */
public record CommandFrame(int subId, long correlation, String commandId, FieldMap params) {

    public CommandFrame {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(params, "params");
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId must not be blank");
        }
    }
}
