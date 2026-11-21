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

import com.soliscode.webui.workspace.Workspace;
import com.soliscode.webui.workspace.WorkspaceRepository;

/**
 * Hosts the owner-scoped workspace store (doc 09 §Tenancy) for the monolith and serves the WS_*
 * family (doc 08). Container-instantiated endpoints reach it via {@link #instance()}; every call
 * passes the authenticated session's subject so a user only ever touches their own resources. The
 * in-memory repository is the MVP; a SQL-backed store (with settings + user themes on the same
 * family) replaces it without changing the contract.
 */
@Component
public final class WorkspaceService {

    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceService.class);
    private static volatile @Nullable WorkspaceService instance;

    private final WorkspaceRepository repository = new WorkspaceRepository();

    /** Creates the service over a fresh, empty in-memory repository. */
    public WorkspaceService() {
        // The repository is built above; register() publishes this instance once the context is up.
    }

    @PostConstruct
    void register() {
        instance = this;
        LOG.info("workspace service ready (in-memory, owner-scoped)");
    }

    /**
     * The running service, or null before startup (container-instantiated endpoints use this).
     *
     * @return the registered service, or null before it registers
     */
    public static @Nullable WorkspaceService instance() {
        return instance;
    }

    /**
     * One of the subject's workspaces.
     *
     * @param subject the authenticated session's subject, whose resources alone are reached
     * @param id      the workspace id
     * @return the workspace, or empty if the subject owns none with that id
     */
    public Optional<Workspace> get(final String subject, final String id) {
        return repository.get(subject, id);
    }

    /**
     * All of the subject's workspaces.
     *
     * @param subject the authenticated session's subject, whose resources alone are reached
     * @return the subject's workspaces, ordered by id; empty when none
     */
    public List<Workspace> list(final String subject) {
        return repository.list(subject);
    }

    /**
     * Creates or replaces one of the subject's workspaces (last write wins).
     *
     * @param subject  the authenticated session's subject, whose resources alone are reached
     * @param id       the workspace id
     * @param name     the workspace's display name
     * @param document the serialized layout
     * @return the stored workspace with its bumped revision, or empty when a resource cap refuses it
     *         (an oversized name or document, or a new id past the per-subject cap)
     */
    public Optional<Workspace> put(final String subject, final String id, final String name,
            final String document) {
        return repository.put(subject, id, name, document);
    }

    /**
     * Deletes one of the subject's workspaces (idempotent).
     *
     * @param subject the authenticated session's subject, whose resources alone are reached
     * @param id      the workspace id
     * @return true if a workspace was removed, false if the subject owned none with that id
     */
    public boolean delete(final String subject, final String id) {
        return repository.delete(subject, id);
    }

    /** Dev/test only: clear every subject's workspaces (the e2e harness resets shared state between tests). */
    void clearAll() {
        repository.clearAll();
    }
}
