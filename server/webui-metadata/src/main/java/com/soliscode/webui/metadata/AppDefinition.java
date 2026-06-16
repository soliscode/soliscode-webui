package com.soliscode.webui.metadata;

/**
 * A validated, immutable Application Definition version (doc 07): its app id + semver version, a
 * content {@code etag} (for ETag-style caching, doc 08 §Metadata), and the canonical JSON document.
 */
public record AppDefinition(String appId, String version, String etag, String json) {}
