/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

/**
 * A {@link FilterSpec} that cannot be compiled against the table schema — an unknown column, an
 * operator that doesn't apply to the column's type, an unparseable value, or a cap exceeded. It is a
 * client error: the transport layer maps it to {@code SUBSCRIBE_REJECT {INVALID_FILTER}} (doc 08).
 */
public final class FilterCompileException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message a human-readable reason the filter could not be compiled
     */
    public FilterCompileException(final String message) {
        super(message);
    }
}
