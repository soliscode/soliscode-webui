/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Objects;

/**
 * A per-field validation error returned by a {@link CommandCallback#reject} (plugin-spi.md), so a form can
 * surface the message against the offending input.
 *
 * @param field   the parameter/field id the error applies to
 * @param message a human-readable message
 */
public record FieldError(String field, String message) {

    /**
     * Validates the error.
     *
     * @throws NullPointerException     if {@code field} or {@code message} is null
     * @throws IllegalArgumentException if {@code field} is blank
     */
    public FieldError {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(message, "message");
        if (field.isBlank()) {
            throw new IllegalArgumentException("field must not be blank");
        }
    }
}
