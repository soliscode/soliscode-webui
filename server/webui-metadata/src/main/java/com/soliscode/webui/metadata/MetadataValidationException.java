package com.soliscode.webui.metadata;

import java.util.List;

/** Thrown when an Application Definition fails validation; carries every precise {@link MetadataError}. */
public final class MetadataValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<MetadataError> errors;

    public MetadataValidationException(final List<MetadataError> validationErrors) {
        super("invalid application definition: " + validationErrors);
        this.errors = List.copyOf(validationErrors);
    }

    public List<MetadataError> errors() {
        return errors;
    }
}
