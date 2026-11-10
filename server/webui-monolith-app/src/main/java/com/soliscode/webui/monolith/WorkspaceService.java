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

    @PostConstruct
    void register() {
        instance = this;
        LOG.info("workspace service ready (in-memory, owner-scoped)");
    }

    /** The running service, or null before startup (container-instantiated endpoints use this). */
    public static @Nullable WorkspaceService instance() {
        return instance;
    }

    public Optional<Workspace> get(final String subject, final String id) {
        return repository.get(subject, id);
    }

    public List<Workspace> list(final String subject) {
        return repository.list(subject);
    }

    public Optional<Workspace> put(final String subject, final String id, final String name,
            final String document) {
        return repository.put(subject, id, name, document);
    }

    public boolean delete(final String subject, final String id) {
        return repository.delete(subject, id);
    }

    /** Dev/test only: clear every subject's workspaces (the e2e harness resets shared state between tests). */
    void clearAll() {
        repository.clearAll();
    }
}
