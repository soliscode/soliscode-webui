/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

/**
 * A single precise validation failure: a JSON-pointer-ish {@code path} into the Application
 * Definition and a human-readable {@code message} (doc 07: invalid definitions are rejected with
 * precise errors).
 *
 * @param path    where the failure is, a JSON-pointer-ish path into the document (e.g. {@code /commands/0/id})
 * @param message what is wrong there, for the author to read
 */
public record MetadataError(String path, String message) {

    @Override
    public String toString() {
        return path + ": " + message;
    }
}
