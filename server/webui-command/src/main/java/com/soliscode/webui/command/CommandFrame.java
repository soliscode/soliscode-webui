package com.soliscode.webui.command;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A decoded COMMAND submission from a session (command-router.md): the command stream id, the client's
 * per-session correlation, the command id, the bound parameters, and an optional bulk {@code group_id}.
 *
 * <p>{@code groupId} (1.11, #67) is the client-generated id shared by the N submissions of one bulk
 * {@code per-row} fan-out, carried into the audit trail so they record as ONE user action. Blank ⇒
 * ungrouped (an ordinary single command). It is an audit-correlation HINT only — never routing, auth, or
 * idempotency — so the router treats each command independently regardless.
 */
public record CommandFrame(int subId, long correlation, String commandId, FieldMap params, String groupId) {

    public CommandFrame {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(params, "params");
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId must not be blank");
        }
        groupId = groupId == null ? "" : groupId;   // normalize absent → ungrouped
    }

    /** An ungrouped submission (an ordinary single command, no bulk {@code group_id}). */
    public static CommandFrame ungrouped(final int subId, final long correlation, final String commandId,
            final FieldMap params) {
        return new CommandFrame(subId, correlation, commandId, params, "");
    }
}
