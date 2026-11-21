/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.io.Serial;

/**
 * A type error during an {@link Expr} walk (member access on a scalar, arithmetic on a string, …): the twin
 * of the TS {@code ExprRuntimeError}. {@link Expr#bool} reads it as {@code false}.
 */
public final class ExprRuntimeException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * A runtime type error.
     *
     * @param message what went wrong
     */
    public ExprRuntimeException(final String message) {
        super(message);
    }
}
