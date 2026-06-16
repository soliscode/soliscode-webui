package com.soliscode.webui.workspace;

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

    private final Map<String, Map<String, Workspace>> bySubject = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public WorkspaceRepository() {
        this(System::currentTimeMillis);
    }

    /** Test seam: an injectable clock so {@code modifiedMs} is deterministic. */
    WorkspaceRepository(final LongSupplier clockSource) {
        this.clock = clockSource;
    }

    /**
     * Creates or replaces the caller's resource {@code id} (last-write-wins), returning the stored
     * value with its bumped revision. Atomic per (subject, id) so concurrent saves can't lose a
     * revision increment.
     */
    public Workspace put(final String subject, final String id, final String name,
            final String document) {
        requireNonBlank(subject, "subject");
        requireNonBlank(id, "id");
        final Map<String, Workspace> owned =
                bySubject.computeIfAbsent(subject, key -> new ConcurrentHashMap<>());
        return owned.compute(id, (key, previous) -> {
            final long revision = previous == null ? 1 : previous.revision() + 1;
            return new Workspace(id, subject, name, document, revision, clock.getAsLong());
        });
    }

    /** The caller's resource {@code id}, if they own one. */
    public Optional<Workspace> get(final String subject, final String id) {
        return Optional.ofNullable(bySubject.getOrDefault(subject, Map.of()).get(id));
    }

    /** All of the caller's resources, ordered by id for a stable listing. */
    public List<Workspace> list(final String subject) {
        return bySubject.getOrDefault(subject, Map.of()).values().stream()
                .sorted(Comparator.comparing(Workspace::id))
                .toList();
    }

    /** Deletes the caller's resource {@code id}; returns true if one was removed (idempotent). */
    public boolean delete(final String subject, final String id) {
        final Map<String, Workspace> owned = bySubject.get(subject);
        return owned != null && owned.remove(id) != null;
    }

    private static void requireNonBlank(final String value, final String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
