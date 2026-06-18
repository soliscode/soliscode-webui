package com.soliscode.webui.command;

import java.util.List;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A lifecycle event the router emits toward the session (command-router.md). The gateway translates each
 * to its SWP frame (COMMAND_ACK/RESULT/REJECT/TIMEOUT); the router stays protocol-agnostic. Exactly one
 * terminal ({@link Result} | {@link Reject} | {@link Timeout}) is emitted per command, after an optional
 * {@link Ack}.
 */
public sealed interface CommandEvent
        permits CommandEvent.Ack, CommandEvent.Result, CommandEvent.Reject, CommandEvent.Timeout {

    long correlation();

    /** Accepted for delivery (not executed). */
    record Ack(long correlation, long serverTsMicros) implements CommandEvent {
    }

    /** Terminal success. */
    record Result(long correlation, FieldMap payload) implements CommandEvent {
        public Result {
            Objects.requireNonNull(payload, "payload");
        }
    }

    /** Terminal failure with a stable code and any per-field errors. */
    record Reject(long correlation, String code, String message, List<FieldError> fieldErrors)
            implements CommandEvent {
        public Reject {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
            fieldErrors = List.copyOf(Objects.requireNonNull(fieldErrors, "fieldErrors"));
        }
    }

    /** Terminal timeout — no reply within the deadline (the downstream may still have executed). */
    record Timeout(long correlation, long timeoutMs) implements CommandEvent {
    }

    /** A per-field validation error (mapped to a form input by id). */
    record FieldError(String field, String message) {
        public FieldError {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(message, "message");
        }
    }
}
