package com.soliscode.webui.workspace;

/**
 * One stored owner-scoped resource (a saved workspace, and later a settings blob or user theme).
 * {@code subject} is the owner's stable OIDC {@code sub} claim (doc 09 §Tenancy) — the repository
 * keys on it so a user only ever reaches their own. {@code document} is opaque JSON (the client owns
 * its shape, e.g. a workspace {windows, panels}). {@code revision} is the monotonic last-write-wins
 * counter bumped on every save.
 */
public record Workspace(
        String id,
        String subject,
        String name,
        String document,
        long revision,
        long modifiedMs) {
}
