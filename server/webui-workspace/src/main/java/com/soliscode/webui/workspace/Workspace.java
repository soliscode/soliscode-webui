/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.workspace;

/**
 * One stored owner-scoped resource (a saved workspace, and later a settings blob or user theme).
 * {@code subject} is the owner's stable OIDC {@code sub} claim (doc 09 §Tenancy) — the repository
 * keys on it so a user only ever reaches their own. {@code document} is opaque JSON (the client owns
 * its shape, e.g. a workspace {windows, panels}). {@code revision} is the monotonic last-write-wins
 * counter bumped on every save.
 *
 * @param id the resource's id, unique within its owner's resources
 * @param subject the owner's OIDC {@code sub} claim
 * @param name the display name the owner gave it
 * @param document the client-owned JSON document, stored and returned verbatim
 * @param revision the save count for this (subject, id): 1 on creation, incremented by each replace
 * @param modifiedMs when it was last saved, in epoch milliseconds
 */
public record Workspace(
        String id,
        String subject,
        String name,
        String document,
        long revision,
        long modifiedMs) {
}
