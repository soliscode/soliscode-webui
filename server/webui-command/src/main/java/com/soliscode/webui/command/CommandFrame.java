/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
 *
 * @param subId the command stream id the submission arrived on
 * @param correlation the client's per-session correlation; the router's idempotency key within a session
 * @param commandId the id of the metadata command the client asks to run (the router rejects an unknown one)
 * @param params the bound parameters, keyed by parameter id
 * @param groupId the bulk fan-out id, or blank when ungrouped; a null (from code outside NullAway) becomes
 *     blank, and an id longer than 64 {@code char}s is cut to its first 64
 */
public record CommandFrame(int subId, long correlation, String commandId, FieldMap params, String groupId) {

    /** Cap on the client-supplied {@code group_id} (a UUID is 36). Bounds what reaches the audit sink so a
     *  forged, frame-sized id can't overflow the audit detail column and force an ACK-blocking audit drop. */
    private static final int MAX_GROUP_ID = 64;

    /**
     * Validates the frame and normalizes {@code groupId}: null becomes blank, and an over-long id is cut to
     * 64 {@code char}s.
     *
     * @param subId the command stream id
     * @param correlation the client's per-session correlation
     * @param commandId the command id to run
     * @param params the bound parameters
     * @param groupId the bulk fan-out id, or blank when ungrouped; a null (from code outside NullAway) becomes
     *     blank. Not {@code @Nullable}: a compact constructor's parameters are the components, and an explicit
     *     canonical one trips Checkstyle's {@code HiddenField} (#336)
     * @throws NullPointerException if {@code commandId} or {@code params} is null
     * @throws IllegalArgumentException if {@code commandId} is blank
     */
    public CommandFrame {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(params, "params");
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId must not be blank");
        }
        // Normalize absent → ungrouped, and bound an over-long (forged) id — it is an audit hint only, and
        // the N rows of a real fan-out all carry the same id, so a bounded prefix still correlates them.
        groupId = groupId == null ? "" : groupId.substring(0, Math.min(groupId.length(), MAX_GROUP_ID));
    }

    /**
     * An ungrouped submission (an ordinary single command, no bulk {@code group_id}).
     *
     * @param subId the command stream id
     * @param correlation the client's per-session correlation
     * @param commandId the command id to run
     * @param params the bound parameters
     * @return a frame with a blank {@code groupId}
     * @throws NullPointerException if {@code commandId} or {@code params} is null
     * @throws IllegalArgumentException if {@code commandId} is blank
     */
    public static CommandFrame ungrouped(final int subId, final long correlation, final String commandId,
            final FieldMap params) {
        return new CommandFrame(subId, correlation, commandId, params, "");
    }
}
