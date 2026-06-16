package com.soliscode.webui.metadata;

/**
 * A single precise validation failure: a JSON-pointer-ish {@code path} into the Application
 * Definition and a human-readable {@code message} (doc 07: invalid definitions are rejected with
 * precise errors).
 */
public record MetadataError(String path, String message) {

    @Override
    public String toString() {
        return path + ": " + message;
    }
}
