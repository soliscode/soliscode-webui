/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

/**
 * A validated, immutable Application Definition version (doc 07): its app id + semver version, a
 * content {@code etag} (for ETag-style caching, doc 08 §Metadata), and the canonical JSON document.
 *
 * @param appId   the document's {@code app.id}
 * @param version the document's {@code app.version}; a stored version's content never changes
 * @param etag    a weak ETag ({@code W/"…"}) over the JSON text, so identical content yields the same tag
 * @param json    the definition exactly as published
 */
public record AppDefinition(String appId, String version, String etag, String json) {}
