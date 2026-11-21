/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.workspace;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Owner-scoping + last-write-wins for the workspace store (doc 09 §Tenancy). */
class WorkspaceRepositoryTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final WorkspaceRepository repository = new WorkspaceRepository(now::get);

    @Test
    void putStoresAtRevisionOneThenBumpsAndStampsTime() {
        now.set(1_000);
        final Workspace first = repository.put("user-1", "ws-1", "Trading", "{\"v\":1}").orElseThrow();
        assertEquals(1, first.revision());
        assertEquals("user-1", first.subject());
        assertEquals(1_000, first.modifiedMs());

        now.set(2_000);
        final Workspace second =
                repository.put("user-1", "ws-1", "Trading", "{\"v\":2}").orElseThrow();
        assertEquals(2, second.revision(), "re-put bumps the revision (last-write-wins)");
        assertEquals(2_000, second.modifiedMs());
        assertEquals("{\"v\":2}", repository.get("user-1", "ws-1").orElseThrow().document());
    }

    @Test
    void getIsOwnerScoped() {
        repository.put("user-1", "ws-1", "Trading", "{}");
        assertTrue(repository.get("user-1", "ws-1").isPresent());
        // Another subject cannot read it, even knowing the id (no cross-user access; doc 09).
        assertTrue(repository.get("user-2", "ws-1").isEmpty());
        assertTrue(repository.get("user-1", "missing").isEmpty());
    }

    @Test
    void listReturnsOnlyTheCallersResourcesOrderedById() {
        repository.put("user-1", "ws-b", "B", "{}");
        repository.put("user-1", "ws-a", "A", "{}");
        repository.put("user-2", "ws-c", "C", "{}");

        final List<Workspace> mine = repository.list("user-1");
        assertEquals(List.of("ws-a", "ws-b"), mine.stream().map(Workspace::id).toList());
        assertTrue(mine.stream().allMatch(w -> "user-1".equals(w.subject())));
        assertEquals(List.of("ws-c"), repository.list("user-2").stream().map(Workspace::id).toList());
        assertTrue(repository.list("stranger").isEmpty());
    }

    @Test
    void deleteIsOwnerScopedAndIdempotent() {
        repository.put("user-1", "ws-1", "Trading", "{}");
        // Another subject's delete of the same id is a no-op (it isn't theirs).
        assertFalse(repository.delete("user-2", "ws-1"));
        assertTrue(repository.get("user-1", "ws-1").isPresent());

        assertTrue(repository.delete("user-1", "ws-1"));
        assertTrue(repository.get("user-1", "ws-1").isEmpty());
        // Deleting again is a harmless no-op.
        assertFalse(repository.delete("user-1", "ws-1"));
    }

    @Test
    void clearAllRemovesEverySubjectsResources() {
        repository.put("user-1", "ws-1", "A", "{}");
        repository.put("user-2", "ws-2", "B", "{}");

        repository.clearAll();

        assertTrue(repository.list("user-1").isEmpty());
        assertTrue(repository.list("user-2").isEmpty());
        assertTrue(repository.get("user-1", "ws-1").isEmpty());
    }

    @Test
    void defaultConstructorStampsWallClockTime() {
        final long before = System.currentTimeMillis();
        final Workspace stored =
                new WorkspaceRepository().put("user-1", "ws-1", "n", "{}").orElseThrow();
        assertTrue(stored.modifiedMs() >= before, "default clock stamps wall-clock time");
    }

    @Test
    void rejectsOversizedNameOrDocument() {
        final String hugeName = "x".repeat(WorkspaceRepository.MAX_NAME_BYTES + 1);
        assertTrue(repository.put("user-1", "ws-1", hugeName, "{}").isEmpty(), "oversized name");
        final String hugeDoc = "y".repeat(WorkspaceRepository.MAX_DOCUMENT_BYTES + 1);
        assertTrue(repository.put("user-1", "ws-1", "ok", hugeDoc).isEmpty(), "oversized document");
        // Nothing was stored.
        assertTrue(repository.get("user-1", "ws-1").isEmpty());
    }

    @Test
    void capsTheNumberOfWorkspacesPerSubjectButStillAllowsReplacingExisting() {
        for (int i = 0; i < WorkspaceRepository.MAX_WORKSPACES_PER_SUBJECT; i++) {
            assertTrue(repository.put("user-1", "ws-" + i, "n", "{}").isPresent());
        }
        // A new id beyond the cap is rejected...
        assertTrue(repository.put("user-1", "overflow", "n", "{}").isEmpty(), "new id past the cap");
        assertEquals(WorkspaceRepository.MAX_WORKSPACES_PER_SUBJECT, repository.list("user-1").size());
        // ...but replacing an existing id is always allowed (it doesn't grow the set).
        assertTrue(repository.put("user-1", "ws-0", "renamed", "{}").isPresent());
        // The cap is per subject — another user has their own budget.
        assertTrue(repository.put("user-2", "ws-0", "n", "{}").isPresent());
    }

    @Test
    void putRejectsBlankSubjectOrId() {
        assertThrows(IllegalArgumentException.class, () -> repository.put("", "ws-1", "n", "{}"));
        assertThrows(IllegalArgumentException.class, () -> repository.put("user-1", " ", "n", "{}"));
    }
}
