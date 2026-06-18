package com.soliscode.webui.datasource.spi;

import java.util.List;

import com.soliscode.webui.common.field.FieldMap;

/**
 * The plugin's reply channel for {@link DataSourcePlugin#execute} (plugin-spi.md). It is a small state
 * machine: {@code PENDING → (ACKED) → RESULT | REJECT}. {@link #ack()} is optional and at most once,
 * before the terminal call; an ack is <em>not</em> terminal. Exactly one terminal call ({@link #result}
 * <em>xor</em> {@link #reject}) must be made before the request's deadline. The host forwards only the
 * first valid transition — duplicate or post-terminal calls are contract violations (and, after the
 * host's timeout, late calls are ignored, so the plugin must still stop the underlying work promptly).
 * If {@code execute} throws before a terminal call — whether or not it had acked — the host completes the
 * command as an internal rejection. The callback is safe to invoke from any thread; the host serializes
 * and enforces the single-terminal contract.
 */
public interface CommandCallback {

    /** Optional acknowledgement that the command was accepted for processing (at most once, pre-terminal). */
    void ack();

    /** Terminal success with a result payload. */
    void result(FieldMap payload);

    /** Terminal failure with a stable {@code code}, a message, and any per-field errors. */
    void reject(String code, String message, List<FieldError> fieldErrors);
}
