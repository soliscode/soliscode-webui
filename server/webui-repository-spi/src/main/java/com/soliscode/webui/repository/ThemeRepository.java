/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import java.util.List;
import java.util.Optional;

/**
 * Owner-scoped persistence for user-owned color themes (ADR-0017; repository-and-audit.md). Themes are
 * keyed by {@code (userId, appId)} with the same server-side tenancy as workspaces/settings (doc 09):
 * a theme follows the user across devices but is scoped per app, so one made in one app is never
 * surfaced in an unrelated one. Every accessor takes {@code userId} and {@code appId} and enforces
 * ownership in the query — cross-user and cross-app access are structurally impossible, not merely
 * checked.
 *
 * <p>Unlike {@code WorkspaceRepository} (whose {@code list} omits the heavy document), {@link #list}
 * returns the FULL {@link ThemeDoc}s: themes are few (a small per-tenant cap) and small, and the client
 * theme store needs the complete definitions to populate the picker (theme-engine.md
 * {@code ThemeStore.list(): ThemeDefinition[]}), so a single round trip returns everything.
 */
public interface ThemeRepository {

    /**
     * The owner's themes for this app, full documents included. Empty when none.
     *
     * @param userId the owner whose themes are read
     * @param appId the app the themes belong to
     * @return the owner's themes in that app
     */
    List<ThemeDoc> list(String userId, String appId);

    /**
     * One theme by id within the {@code (userId, appId)} tenancy; empty when none.
     *
     * @param userId the owner whose theme is read
     * @param appId the app the theme belongs to
     * @param themeId the theme's id
     * @return the theme, or empty when the tenancy has none with that id
     */
    Optional<ThemeDoc> get(String userId, String appId, String themeId);

    /**
     * Upserts a theme into the {@code (userId, appId)} tenancy and returns the stored document with its
     * bumped {@code revision}. Last-writer-wins (the revision is a save counter, not an expected-version
     * guard — the WS_* frame carries no expected revision). Returns empty when rejected by a resource
     * guard (per-tenant theme cap, or an over-size name/document) — never a partial write. The count cap
     * is best-effort under concurrency (two simultaneous first-saves of distinct ids can briefly
     * overshoot it by the racing count); it bounds storage abuse, not an exact quota.
     *
     * @param userId the owner the theme is stored for
     * @param appId the app the theme belongs to
     * @param theme the theme to store, keyed by its id
     * @return the stored theme with its new {@code revision}, or empty when a resource guard refused it
     */
    Optional<ThemeDoc> put(String userId, String appId, ThemeDoc theme);

    /**
     * Removes a theme by id within the {@code (userId, appId)} tenancy; idempotent (no-op if absent).
     *
     * @param userId the owner whose theme is removed
     * @param appId the app the theme belongs to
     * @param themeId the theme's id
     */
    void delete(String userId, String appId, String themeId);

    /**
     * Removes EVERY theme across ALL {@code (userId, appId)} tenancies. An administrative escape hatch
     * for the dev/test reset seam (the e2e harness clears shared user state between tests, issue #105) —
     * deliberately NOT reachable from the WS_* family, which stays strictly owner-scoped.
     */
    void clearAll();
}
