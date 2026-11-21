/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

/**
 * One stored user-owned color theme (ADR-0017; repository-and-audit.md §ThemeRepository). A row of the
 * owner-scoped {@code user_theme} table, addressed within a {@code (userId, appId)} tenancy by the
 * accessor parameters — so the document follows the user across devices, scoped per app.
 *
 * <p>{@code documentJson} is the opaque serialized {@code ColorThemeDefinition} (the three-tier token
 * hierarchy, doc 07 §themes); the repository stores and returns it verbatim and never parses it (no
 * theme schema coupling, no Jackson dependency here) — the client engine resolves it. The monolith's
 * {@code ThemeService} checks it against the token rule before it gets here (#310). Provenance/owner are NOT
 * part of the document: ownership is the tenancy key and provenance is always {@code user} for stored
 * rows (built-in/app themes are read-only sources, never persisted here).
 *
 * @param id         theme id, unique within the owning {@code (userId, appId)}
 * @param name       human-readable theme name
 * @param documentJson serialized color-theme definition (opaque JSON object string)
 * @param revision   monotonically increasing save counter (1 on first save; last-writer-wins bump)
 * @param modifiedMs last-write wall-clock time, epoch milliseconds
 */
public record ThemeDoc(
        String id,
        String name,
        String documentJson,
        long revision,
        long modifiedMs) {
}
