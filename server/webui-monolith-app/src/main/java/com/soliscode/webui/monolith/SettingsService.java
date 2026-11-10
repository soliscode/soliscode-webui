package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Optional;

import jakarta.annotation.PostConstruct;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soliscode.webui.repository.SettingDoc;
import com.soliscode.webui.repository.SettingsRepository;

/**
 * Hosts the owner-scoped per-user settings store (issue #54; doc 09 §Tenancy) for the monolith and serves
 * the {@code settings} kind of the WS_* family (doc 08). Container-instantiated endpoints reach it via
 * {@link #instance()}; every call passes the authenticated session's subject, so a user only ever touches
 * their own settings — the {@code (subject)} tenancy is enforced structurally by the repository.
 *
 * <p>Backed by the SQL {@link SettingsRepository} injected by {@link SettingsConfiguration} (like
 * {@link ThemeService}, unlike the in-memory {@link WorkspaceService}), so settings persist and follow
 * the user across devices. Keyed by subject alone — the {@code global} scope is app-independent, and
 * app-scoped values carry the app in their scope-path id ({@code app:<appId>}).
 */
@Component
public final class SettingsService {

    private static final Logger LOG = LoggerFactory.getLogger(SettingsService.class);
    private static volatile @Nullable SettingsService instance;

    private final SettingsRepository repository;

    SettingsService(final SettingsRepository repo) {
        this.repository = repo;
    }

    @PostConstruct
    void register() {
        instance = this;
        LOG.info("settings service ready (SQL-backed, owner-scoped)");
    }

    /** The running service, or null before startup (container-instantiated endpoints use this). */
    public static @Nullable SettingsService instance() {
        return instance;
    }

    public List<SettingDoc> list(final String subject) {
        return repository.list(subject);
    }

    public Optional<SettingDoc> get(final String subject, final String id) {
        return repository.get(subject, id);
    }

    public Optional<SettingDoc> put(final String subject, final SettingDoc document) {
        return repository.put(subject, document);
    }

    public void delete(final String subject, final String id) {
        repository.delete(subject, id);
    }

    /** Dev/test only: clear every tenancy's settings (the e2e harness resets shared state; #105). Package-private:
     * only the dev-profile reset controller (same package) may reach the wipe — it is not app-wide service API. */
    void clearAll() {
        repository.clearAll();
    }
}
