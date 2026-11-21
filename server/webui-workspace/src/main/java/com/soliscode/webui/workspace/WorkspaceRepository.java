/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.workspace;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Owner-scoped store for per-user resources (doc 09 §Tenancy). Every operation takes the caller's
 * {@code subject} (the OIDC {@code sub} claim) and touches only that subject's resources — a user can
 * never read, list, modify, or delete another's, and ids are never guessable across owners because the
 * subject is the outer key, not a value the caller supplies. {@code put} is last-write-wins, bumping a
 * monotonic {@code revision}. The document is stored opaquely (the client owns its shape). In-memory
 * MVP — a SQL-backed store replaces it without changing this contract.
 */
public final class WorkspaceRepository {

    /** Resource caps (doc 09 §Resource limits) bounding this persisted per-user state against abuse. */
    public static final int MAX_WORKSPACES_PER_SUBJECT = 50;
    /** The longest name {@link #put} accepts, in UTF-8 bytes. */
    public static final int MAX_NAME_BYTES = 256;
    /** The longest document {@link #put} accepts, in UTF-8 bytes. */
    public static final int MAX_DOCUMENT_BYTES = 128 * 1024;

    private final Map<String, Map<String, Workspace>> bySubject = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    /** Creates an empty store that stamps {@code modifiedMs} from the wall clock. */
    public WorkspaceRepository() {
        this(System::currentTimeMillis);
    }

    /** Test seam: an injectable clock so {@code modifiedMs} is deterministic. */
    WorkspaceRepository(final LongSupplier clockSource) {
        this.clock = clockSource;
    }

    /**
     * Creates or replaces the caller's resource {@code id} (last-write-wins), returning the stored
     * value with its bumped revision — or empty when a resource cap is exceeded (oversized name/
     * document, or a new id beyond {@link #MAX_WORKSPACES_PER_SUBJECT}). Atomic per (subject, id) so
     * concurrent saves can't lose a revision increment; replacing an existing id never trips the count
     * cap (it doesn't grow the set).
     *
     * @param subject the caller's OIDC {@code sub} claim, the owner the resource is stored under
     * @param id the resource to create or replace, within the caller's resources
     * @param name the display name; at most {@link #MAX_NAME_BYTES} UTF-8 bytes
     * @param document the opaque JSON document; at most {@link #MAX_DOCUMENT_BYTES} UTF-8 bytes
     * @return the stored resource, or empty if a cap refused it (nothing is stored then)
     * @throws IllegalArgumentException if {@code subject} or {@code id} is blank
     */
    public Optional<Workspace> put(final String subject, final String id, final String name,
            final String document) {
        requireNonBlank(subject, "subject");
        requireNonBlank(id, "id");
        if (utf8Length(name) > MAX_NAME_BYTES || utf8Length(document) > MAX_DOCUMENT_BYTES) {
            return Optional.empty();
        }
        final Map<String, Workspace> owned =
                bySubject.computeIfAbsent(subject, key -> new ConcurrentHashMap<>());
        return Optional.ofNullable(owned.compute(id, (key, previous) -> {
            if (previous == null && owned.size() >= MAX_WORKSPACES_PER_SUBJECT) {
                return null; // at capacity for a new id — compute leaves the mapping absent
            }
            final long revision = previous == null ? 1 : previous.revision() + 1;
            return new Workspace(id, subject, name, document, revision, clock.getAsLong());
        }));
    }

    /**
     * The caller's resource {@code id}, if they own one.
     *
     * @param subject the caller's OIDC {@code sub} claim
     * @param id the resource to read, within the caller's resources
     * @return the resource, or empty if the caller has none with that id
     */
    public Optional<Workspace> get(final String subject, final String id) {
        return Optional.ofNullable(bySubject.getOrDefault(subject, Map.of()).get(id));
    }

    /**
     * All of the caller's resources, ordered by id for a stable listing.
     *
     * @param subject the caller's OIDC {@code sub} claim
     * @return the caller's resources sorted by id; empty if they have none
     */
    public List<Workspace> list(final String subject) {
        return bySubject.getOrDefault(subject, Map.of()).values().stream()
                .sorted(Comparator.comparing(Workspace::id))
                .toList();
    }

    /**
     * Deletes the caller's resource {@code id}; returns true if one was removed (idempotent).
     *
     * @param subject the caller's OIDC {@code sub} claim
     * @param id the resource to delete, within the caller's resources
     * @return {@code true} if the caller had a resource with that id and it was removed
     */
    public boolean delete(final String subject, final String id) {
        final Map<String, Workspace> owned = bySubject.get(subject);
        return owned != null && owned.remove(id) != null;
    }

    /**
     * Removes every subject's resources. NOT part of the owner-scoped API — there is no caller subject and
     * it ignores ownership — so it is only for a dev/test reset (the harness clears the shared workspace
     * between tests); production has no path to it.
     */
    public void clearAll() {
        bySubject.clear();
    }

    private static void requireNonBlank(final String value, final String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }

    private static int utf8Length(final String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
