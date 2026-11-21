/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

/** Thrown when an Application Definition fails validation; carries every precise {@link MetadataError}. */
public final class MetadataValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<MetadataError> errors;

    /**
     * Creates the exception, whose message lists every error.
     *
     * @param validationErrors every validation failure found; copied
     */
    public MetadataValidationException(final List<MetadataError> validationErrors) {
        super("invalid application definition: " + validationErrors);
        this.errors = List.copyOf(validationErrors);
    }

    /**
     * The failures that caused this exception.
     *
     * @return every validation failure, as an immutable list
     */
    public List<MetadataError> errors() {
        return errors;
    }
}
