/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Stores Application Definition versions and the active version per app (doc 07: publish = validate
 * → persist → activate). Publishing an invalid definition is rejected with precise errors
 * ({@link MetadataValidationException}); this MVP keeps versions in memory (a SQL-backed store
 * replaces it without changing the contract).
 */
public final class MetadataRepository {

    private final MetadataValidator validator = new MetadataValidator();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Map<String, AppDefinition>> versions = new ConcurrentHashMap<>();
    private final Map<String, String> activeVersion = new ConcurrentHashMap<>();

    /** Creates an empty, in-memory repository with no published versions. */
    public MetadataRepository() {
    }

    /**
     * Validates and stores a new version, making it active; throws on any validation error.
     *
     * @param json   the Application Definition document, as JSON text
     * @param inputs what validation needs beyond the document (ADR-0045 D6). There is deliberately no
     *               overload without it: a publish must say what it knows about the virtual tables.
     * @return the stored definition, now active; re-publishing a version with identical content returns
     *     the definition already stored
     * @throws MetadataValidationException if the document is invalid, or if its version is already
     *     published with different content (versions are immutable)
     */
    public AppDefinition publish(final String json, final ValidationInputs inputs) {
        final List<MetadataError> errors = validator.validate(json, inputs);
        if (!errors.isEmpty()) {
            throw new MetadataValidationException(errors);
        }
        final JsonNode app = parse(json).path("app");
        final String appId = app.path("id").asText();
        final String version = app.path("version").asText();
        final String etag = etag(json);
        final Map<String, AppDefinition> appVersions =
                versions.computeIfAbsent(appId, key -> new ConcurrentHashMap<>());
        final AppDefinition definition = new AppDefinition(appId, version, etag, json);
        // Versions are immutable (doc 07). putIfAbsent makes the first-publish atomic so two
        // concurrent publishes of the same version can't both win: the loser sees the winner's
        // value — identical content is idempotent, different content is rejected.
        final AppDefinition existing = appVersions.putIfAbsent(version, definition);
        if (existing != null && !existing.etag().equals(etag)) {
            throw new MetadataValidationException(List.of(new MetadataError("/app/version",
                    "version " + version + " is already published with different content"
                            + " (versions are immutable)")));
        }
        final AppDefinition stored = existing == null ? definition : existing;
        activeVersion.put(appId, version);
        return stored;
    }

    /**
     * The active version of an app, if any has been published.
     *
     * @param appId the app's {@code app.id}
     * @return the most recently published (activated) version, or empty if the app has none
     */
    public Optional<AppDefinition> active(final String appId) {
        final String version = activeVersion.get(appId);
        return version == null ? Optional.empty() : get(appId, version);
    }

    /**
     * A specific stored version of an app, if present.
     *
     * @param appId   the app's {@code app.id}
     * @param version the {@code app.version} to look up
     * @return that stored version, or empty if it was never published
     */
    public Optional<AppDefinition> get(final String appId, final String version) {
        return Optional.ofNullable(versions.getOrDefault(appId, Map.of()).get(version));
    }

    private JsonNode parse(final String json) {
        try {
            return mapper.readTree(json);
        } catch (final Exception e) {
            // Unreachable: the validator already parsed this JSON successfully.
            throw new IllegalStateException("re-parse of validated definition failed", e);
        }
    }

    /** A weak ETag over the document content (doc 08 §Metadata ETag caching). */
    private static String etag(final String json) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder("W/\"");
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.append('"').toString();
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
