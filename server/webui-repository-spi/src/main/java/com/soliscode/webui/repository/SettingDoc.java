/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

/**
 * One stored per-user settings document (issue #54; settings-framework.md §Persistence). A row of the
 * owner-scoped {@code user_setting} table, addressed within a {@code (userId)} tenancy by {@code id}.
 *
 * <p>Unlike {@link ThemeDoc}, settings are NOT app-scoped in the key: the {@code global} scope must be
 * shared across every app the user runs, so the app-ness (when a value is {@code app}-scoped) is folded
 * into the {@code id} by the client (the scope-path scheme {@code global} / {@code app:<appId>}), and the
 * server stays scope-agnostic. {@code documentJson} is an opaque JSON object — a map of
 * {@code settingId → value} for that one scope path — stored and returned verbatim; the server never
 * parses it (no settings-schema coupling). The client owns the document shape and the id scheme.
 *
 * @param id           the scope-path id, unique within the owning {@code userId} ({@code global} or
 *                     {@code app:<appId>})
 * @param name         opaque label carried by the WS_* frame; unused for settings (the client sends
 *                     {@code ""}) but round-tripped for entry-shape uniformity with workspaces/themes
 * @param documentJson serialized {@code {settingId: value}} map for this scope path (opaque JSON string)
 * @param revision     monotonically increasing save counter (1 on first save; last-writer-wins bump)
 * @param modifiedMs   last-write wall-clock time, epoch milliseconds
 */
public record SettingDoc(
        String id,
        String name,
        String documentJson,
        long revision,
        long modifiedMs) {
}
