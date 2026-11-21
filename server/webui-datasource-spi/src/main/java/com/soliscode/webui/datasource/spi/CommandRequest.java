/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A command for a {@link DataSourcePlugin#execute} call (plugin-spi.md): the metadata-defined command, a
 * route id (for idempotency/routing), the bound parameters, trace propagation, and the host-enforced
 * deadline.
 *
 * @param commandId    the metadata command id to execute
 * @param routeId      a unique id for this invocation (idempotency / correlation)
 * @param params       the bound command parameters: every DECLARED parameter here has been validated by the
 *                     host, and one a param rule hid is not here at all (ADR-0055 D2); an undeclared id
 *                     passes through unvalidated (#367)
 * @param traceContext trace-propagation headers to carry into the downstream call
 * @param timeout      the deadline after which the host abandons the call (must be positive)
 */
public record CommandRequest(String commandId, UUID routeId, FieldMap params,
        Map<String, String> traceContext, Duration timeout) {

    /**
     * Validates the request and takes an unmodifiable copy of {@code traceContext}.
     *
     * @throws NullPointerException     if any component is null
     * @throws IllegalArgumentException if {@code commandId} is blank or {@code timeout} is not positive
     */
    public CommandRequest {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(routeId, "routeId");
        Objects.requireNonNull(params, "params");
        Objects.requireNonNull(traceContext, "traceContext");
        Objects.requireNonNull(timeout, "timeout");
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId must not be blank");
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        traceContext = Map.copyOf(traceContext);
    }
}
