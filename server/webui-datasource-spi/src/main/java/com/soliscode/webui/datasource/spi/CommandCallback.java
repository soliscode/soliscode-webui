/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.List;

import com.soliscode.webui.common.field.FieldMap;

/**
 * The plugin's reply channel for {@link DataSourcePlugin#execute} (plugin-spi.md). It is a small state
 * machine: {@code PENDING → (ACKED) → RESULT | REJECT}. {@link #ack()} is optional and at most once,
 * before the terminal call; an ack is <em>not</em> terminal. Exactly one terminal call ({@link #result}
 * <em>xor</em> {@link #reject}) must be made before the request's deadline. The host forwards only the
 * first valid transition — duplicate or post-terminal calls are contract violations. After the router's
 * deadline a late terminal is not forwarded to the user, who has already been told the outcome is unknown,
 * so the plugin must still stop the underlying work promptly; the adapter side keeps no deadline, though,
 * so a late {@link #result} still runs the host's own success effects, such as a command's
 * {@code refreshes} (#316).
 * If {@code execute} throws before a terminal call — whether or not it had acked — the host completes the
 * command as an internal rejection. The callback is safe to invoke from any thread; the host serializes
 * and enforces the single-terminal contract.
 */
public interface CommandCallback {

    /** Optional acknowledgement that the command was accepted for processing (at most once, pre-terminal). */
    void ack();

    /**
     * Terminal success with a result payload.
     *
     * <p><strong>A result says the command's effect is visible to readers.</strong> A command whose
     * metadata names {@code refreshes} has those tables re-read the moment this arrives (#316), so a
     * plugin that answers before it commits, or that only starts work it finishes later, gets a re-read
     * of the old state. Answer when the effect lands, or, for a table your own source serves, call
     * {@link PluginContext#invalidate} then.
     *
     * @param payload the command's result fields, as returned to the caller
     */
    void result(FieldMap payload);

    /**
     * Terminal failure with a stable {@code code}, a message, and any per-field errors.
     *
     * @param code        a stable, machine-readable reason the caller can branch on
     * @param message     a human-readable explanation shown to the user
     * @param fieldErrors per-parameter errors a form can show against its inputs; empty when the failure is
     *                    not tied to a field
     */
    void reject(String code, String message, List<FieldError> fieldErrors);
}
