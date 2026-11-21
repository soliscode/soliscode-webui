/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import java.util.List;
import java.util.Optional;

/**
 * Owner-scoped persistence for per-user settings documents (issue #54; ADR-0010 Repository SPI family;
 * settings-framework.md §Persistence). Settings persist one opaque document per <em>scope path</em>
 * ({@code global}, {@code app:<appId>}) — a map of {@code settingId → value} — keyed by
 * {@code (userId, id)}. Every accessor takes {@code userId} and enforces ownership in the query, so
 * cross-user access is structurally impossible, not merely checked (doc 09 §Tenancy).
 *
 * <p>Keyed by {@code userId} alone — NOT {@code (userId, appId)} like {@link ThemeRepository} — because
 * the {@code global} scope is app-independent; app-scoped values carry the app in their {@code id}
 * instead ({@code app:<appId>}). Like themes and unlike workspaces, {@link #list} returns FULL documents:
 * the client hydrates its entire cascade from one round trip at login, so every scope-path document must
 * carry its body.
 */
public interface SettingsRepository {

    /**
     * The owner's settings documents (all scope paths), full bodies included. Empty when none.
     *
     * @param userId the owner whose documents are read
     * @return the owner's documents, one per scope path
     */
    List<SettingDoc> list(String userId);

    /**
     * One settings document by scope-path id within the {@code userId} tenancy; empty when none.
     *
     * @param userId the owner whose document is read
     * @param id the scope path, such as {@code global} or {@code app:<appId>}
     * @return the document, or empty when the owner has none at that scope path
     */
    Optional<SettingDoc> get(String userId, String id);

    /**
     * Upserts a settings document into the {@code userId} tenancy and returns the stored document with its
     * bumped {@code revision}. Last-writer-wins (the revision is a save counter, not an expected-version
     * guard — the WS_* frame carries no expected revision). Returns empty when rejected by a resource
     * guard (per-user document cap, or an over-size id/name/document) — never a partial write.
     *
     * @param userId the owner the document is stored for
     * @param document the document to store; its {@code id} is the scope path
     * @return the stored document with its new {@code revision}, or empty when a resource guard refused it
     */
    Optional<SettingDoc> put(String userId, SettingDoc document);

    /**
     * Removes a settings document by scope-path id within the {@code userId} tenancy; idempotent.
     *
     * @param userId the owner whose document is removed
     * @param id the scope path, such as {@code global} or {@code app:<appId>}
     */
    void delete(String userId, String id);

    /**
     * Removes EVERY settings document across ALL {@code userId} tenancies. An administrative escape
     * hatch for the dev/test reset seam (the e2e harness clears shared user state between tests,
     * issue #105) — deliberately NOT reachable from the WS_* family, which stays strictly owner-scoped.
     */
    void clearAll();
}
