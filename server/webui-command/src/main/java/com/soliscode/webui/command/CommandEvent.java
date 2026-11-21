/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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

    /**
     * The client's per-session correlation of the command this event belongs to, echoed from its
     * {@link CommandFrame}.
     *
     * @return the submission's correlation
     */
    long correlation();

    /**
     * Accepted for delivery (not executed).
     *
     * @param correlation the submission's correlation
     * @param serverTsMicros the server wall-clock time of the ACK, in microseconds since the epoch
     *     (millisecond precision)
     */
    record Ack(long correlation, long serverTsMicros) implements CommandEvent {
    }

    /**
     * Terminal success.
     *
     * @param correlation the submission's correlation
     * @param payload the adapter's result fields
     */
    record Result(long correlation, FieldMap payload) implements CommandEvent {
        /**
         * Rejects a null payload.
         *
         * @param correlation the submission's correlation
         * @param payload the adapter's result fields
         * @throws NullPointerException if {@code payload} is null
         */
        public Result {
            Objects.requireNonNull(payload, "payload");
        }
    }

    /**
     * Terminal failure with a stable code and any per-field errors.
     *
     * @param correlation the submission's correlation
     * @param code the stable rejection code: one of the router's ({@code UNKNOWN_COMMAND},
     *     {@code RATE_LIMITED}, {@code FORBIDDEN}, {@code VALIDATION}, {@code ROUTING_UNAVAILABLE},
     *     {@code PROTOCOL_VIOLATION}), the adapter's own, or one set by whoever builds the event (the
     *     monolith's gateway sends {@code BAD_REQUEST} for a frame it cannot decode)
     * @param message a human-readable reason
     * @param fieldErrors the per-parameter errors; empty unless the rejection is about specific fields
     */
    record Reject(long correlation, String code, String message, List<FieldError> fieldErrors)
            implements CommandEvent {
        /**
         * Rejects a null component and copies {@code fieldErrors} immutably.
         *
         * @param correlation the submission's correlation
         * @param code the stable rejection code
         * @param message a human-readable reason
         * @param fieldErrors the per-parameter errors
         * @throws NullPointerException if {@code code}, {@code message} or {@code fieldErrors} is null, or
         *     {@code fieldErrors} holds a null
         */
        public Reject {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
            fieldErrors = List.copyOf(Objects.requireNonNull(fieldErrors, "fieldErrors"));
        }
    }

    /**
     * Terminal timeout — no reply within the deadline (the downstream may still have executed). The router
     * also emits it when the submission audit was dropped, since the outcome is then equally unknown.
     *
     * @param correlation the submission's correlation
     * @param timeoutMs the command's deadline, in milliseconds
     */
    record Timeout(long correlation, long timeoutMs) implements CommandEvent {
    }

    /**
     * A per-field validation error (mapped to a form input by id).
     *
     * @param field the id of the parameter in error
     * @param message what is wrong with it, e.g. {@code is required}
     */
    record FieldError(String field, String message) {
        /**
         * Rejects a null component.
         *
         * @param field the id of the parameter in error
         * @param message what is wrong with it
         * @throws NullPointerException if {@code field} or {@code message} is null
         */
        public FieldError {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(message, "message");
        }
    }
}
