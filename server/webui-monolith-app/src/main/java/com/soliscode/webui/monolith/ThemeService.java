/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Optional;

import jakarta.annotation.PostConstruct;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.ThemeTokenValues;
import com.soliscode.webui.repository.ThemeDoc;
import com.soliscode.webui.repository.ThemeRepository;

/**
 * Hosts the owner-scoped user-theme store (ADR-0017; doc 09 §Tenancy) for the monolith and serves the
 * {@code theme} kind of the WS_* family (doc 08). Container-instantiated endpoints reach it via
 * {@link #instance()}; every call passes the authenticated session's subject AND the connected app id,
 * so a user only ever touches their own themes within the app they made them in — the
 * {@code (subject, appId)} tenancy is enforced structurally by the repository.
 *
 * <p>Unlike {@link WorkspaceService} (in-memory MVP), this is backed by the SQL {@link ThemeRepository}
 * injected by {@link ThemeConfiguration}, so user themes persist and follow the user across devices.
 */
@Component
public final class ThemeService {

    private static final Logger LOG = LoggerFactory.getLogger(ThemeService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile @Nullable ThemeService instance;

    private final ThemeRepository repository;

    ThemeService(final ThemeRepository repo) {
        this.repository = repo;
    }

    @PostConstruct
    void register() {
        instance = this;
        LOG.info("theme service ready (SQL-backed, owner+app-scoped)");
    }

    /**
     * The running service, or null before startup (container-instantiated endpoints use this).
     *
     * @return the registered service, or null before it registers
     */
    public static @Nullable ThemeService instance() {
        return instance;
    }

    /**
     * The subject's themes in one app, documents included.
     *
     * @param subject the authenticated session's subject, whose resources alone are reached
     * @param appId   the connected app; themes made in another app are never returned
     * @return the subject's themes for {@code appId}; empty when none
     */
    public List<ThemeDoc> list(final String subject, final String appId) {
        return repository.list(subject, appId);
    }

    /**
     * One of the subject's themes in one app.
     *
     * @param subject the authenticated session's subject, whose resources alone are reached
     * @param appId   the connected app
     * @param id      the theme id
     * @return the theme, or empty if the subject has none with that id in {@code appId}
     */
    public Optional<ThemeDoc> get(final String subject, final String appId, final String id) {
        return repository.get(subject, appId, id);
    }

    /**
     * Store a user theme, unless its document is not a JSON object or carries a token name or value the
     * shared rule refuses (#310): empty, meaning not saved, as a resource-limit rejection already is. A
     * user theme reaches only its owner, and the client refuses it at registration anyway; this is a
     * second layer, so the rule still holds if themes are ever shared, exported or promoted.
     *
     * @param subject the authenticated session's subject, whose resources alone are reached
     * @param appId   the connected app the theme belongs to
     * @param theme   the theme to store
     * @return the stored theme with its bumped revision, or empty if the token rule refuses its document or
     *         a resource guard refuses it (the per-tenant theme cap, or an oversized id, name or document)
     */
    public Optional<ThemeDoc> put(final String subject, final String appId, final ThemeDoc theme) {
        final String error = documentError(theme.documentJson());
        if (error != null) {
            LOG.debug("user theme refused: {}", error); // names a token position, never the value
            return Optional.empty();
        }
        return repository.put(subject, appId, theme);
    }

    /** The reason a stored theme document breaks the token rule, or null. */
    static @Nullable String documentError(final String documentJson) {
        try {
            // Strict about trailing content, as the browser's JSON.parse is: `{…} garbage` would be stored
            // here and then dropped by the client, an invisible row on the user's cap (Codex review, !487).
            final JsonNode document = MAPPER.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(documentJson);
            return document != null && document.isObject()
                    ? ThemeTokenValues.themeTokenError(document)
                    : "the document is not a JSON object";
        } catch (final JsonProcessingException e) {
            return "the document is not JSON";
        }
    }

    /**
     * Removes one of the subject's themes in one app (idempotent).
     *
     * @param subject the authenticated session's subject, whose resources alone are reached
     * @param appId   the connected app
     * @param id      the theme id
     */
    public void delete(final String subject, final String appId, final String id) {
        repository.delete(subject, appId, id);
    }

    /** Dev/test only: clear every tenancy's themes (the e2e harness resets shared state; #105). Package-private:
     * only the dev-profile reset controller (same package) may reach the wipe — it is not app-wide service API. */
    void clearAll() {
        repository.clearAll();
    }
}
