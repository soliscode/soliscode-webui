/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.protocol.generated.v1.WsDelete;
import com.soliscode.webui.protocol.generated.v1.WsEntry;
import com.soliscode.webui.protocol.generated.v1.WsGet;
import com.soliscode.webui.protocol.generated.v1.WsList;
import com.soliscode.webui.protocol.generated.v1.WsPut;
import com.soliscode.webui.protocol.generated.v1.WsResult;
import com.soliscode.webui.repository.SettingDoc;
import com.soliscode.webui.repository.ThemeDoc;
import com.soliscode.webui.workspace.Workspace;

/**
 * Owner-scoped resource CRUD (doc 08 §workspace; doc 09 §Tenancy): the {@code WS_*} replies, decided from
 * the request, the session's subject and the trusted app id.
 *
 * <p>Every op is scoped to the authenticated session's subject ({@code sub}), so a user only ever reaches
 * their own resources — the ownership check is the repository key, never a value the client supplies.
 * The "workspace", "theme", and "settings" kinds are served; an unknown kind yields an empty result
 * (forward-compat: a newer client's kind degrades, not errors). Each service may be null briefly at
 * startup, and each op then serves that kind as unknown.
 *
 * <p>Moved out of {@link SwpEndpoint}, which keeps what only a socket can do: the lifecycle guard, the
 * send and the correlation. What is left here touches no socket, so it is tested without one.
 */
final class WsResources {

    // SwpEndpoint's logger, not this class's: these lines were the endpoint's, and an operator's log
    // configuration names it.
    private static final Logger LOG = LoggerFactory.getLogger(SwpEndpoint.class);
    // WS_* resource kinds (the frame's `resource` discriminator); an unknown kind degrades to an empty
    // result (forward-compat). Workspaces + settings are subject-scoped; themes are (subject, app)-scoped.
    // Settings persist one opaque document per scope path (`global` / `app:<appId>`), id-keyed like
    // workspaces but LISTED with bodies like themes (the client hydrates its whole cascade in one trip).
    private static final String WORKSPACE_RESOURCE = "workspace";
    private static final String THEME_RESOURCE = "theme";
    private static final String SETTINGS_RESOURCE = "settings";

    private final @Nullable WorkspaceService workspaces;
    private final @Nullable ThemeService themes;
    private final @Nullable SettingsService settings;

    WsResources(final @Nullable WorkspaceService workspaceService, final @Nullable ThemeService themeService,
            final @Nullable SettingsService settingsService) {
        this.workspaces = workspaceService;
        this.themes = themeService;
        this.settings = settingsService;
    }

    /** The {@code WS_RESULT} for a {@code WS_GET}: the one entry it names, with its document, or none. */
    WsResult get(final String subject, final Supplier<String> trustedAppId, final WsGet get) {
        final WsResult.Builder reply = WsResult.newBuilder().setResource(get.getResource());
        if (workspaces != null && WORKSPACE_RESOURCE.equals(get.getResource())) {
            workspaces.get(subject, get.getId())
                    .ifPresent(workspace -> reply.addEntries(entry(workspace, true)));
        } else if (themes != null && THEME_RESOURCE.equals(get.getResource()) && !trustedAppId.get().isBlank()) {
            themes.get(subject, trustedAppId.get(), get.getId())
                    .ifPresent(theme -> reply.addEntries(entry(theme, true)));
        } else if (settings != null && SETTINGS_RESOURCE.equals(get.getResource())
                && isAddressableSettingsScope(get.getId(), trustedAppId)) {
            settings.get(subject, get.getId())
                    .ifPresent(doc -> reply.addEntries(entry(doc, true)));
        }
        return reply.build();
    }

    /** The {@code WS_RESULT} for a {@code WS_PUT}: the stored entry, or none when it was rejected. */
    WsResult put(final String subject, final Supplier<String> trustedAppId, final WsPut put) {
        final WsResult.Builder reply = WsResult.newBuilder().setResource(put.getResource());
        // Empty result ⇒ rejected (oversized or at the per-user cap, doc 09); the client treats a
        // PUT that returns no entry as "not saved". A resource this server does not serve logs nothing.
        boolean served = true;
        Optional<WsEntry> stored = Optional.empty();
        if (workspaces != null && WORKSPACE_RESOURCE.equals(put.getResource())
                && !put.getId().isBlank()) {
            stored = workspaces.put(subject, put.getId(), put.getName(), put.getDocument())
                    .map(w -> entry(w, true));
        } else if (themes != null && THEME_RESOURCE.equals(put.getResource()) && !put.getId().isBlank()
                && !trustedAppId.get().isBlank()) {
            // owner = session.subject(), app = trustedAppId() are the tenancy invariants (BOTH
            // server-derived); the client document is stored verbatim and is never trusted for
            // owner/provenance/app scope.
            stored = themes.put(subject, trustedAppId.get(),
                            new ThemeDoc(put.getId(), put.getName(), put.getDocument(), 0L, 0L))
                    .map(t -> entry(t, true));
        } else if (settings != null && SETTINGS_RESOURCE.equals(put.getResource())
                && !put.getId().isBlank() && isAddressableSettingsScope(put.getId(), trustedAppId)) {
            // owner = session.subject() is the tenancy invariant (server-derived); the client document
            // (a {settingId: value} map for one scope path) is stored verbatim and never parsed here.
            stored = settings.put(subject,
                            new SettingDoc(put.getId(), put.getName(), put.getDocument(), 0L, 0L))
                    .map(d -> entry(d, true));
        } else {
            served = false;
        }
        if (served) {
            // ONE line for all three, so no resource can be the one left logging the id raw (#267). The
            // resource is one of the three constants here; the id is the client's.
            stored.ifPresentOrElse(reply::addEntries, () -> LOG.debug(
                    "WS_PUT {} rejected (resource limit or content) for id \"{}\"", put.getResource(),
                    UntrustedText.forLog(put.getId(), UntrustedText.LOG_LIMIT)));
        }
        return reply.build();
    }

    /**
     * The {@code WS_RESULT} for a {@code WS_LIST}, or null when the theme listing must be REFUSED rather
     * than answered: see the comment inside.
     */
    @Nullable WsResult list(final String subject, final Supplier<String> trustedAppId, final WsList list) {
        final WsResult.Builder reply = WsResult.newBuilder().setResource(list.getResource());
        if (workspaces != null && WORKSPACE_RESOURCE.equals(list.getResource())) {
            // Workspace listings carry metadata only; the document body is fetched per-resource via WS_GET.
            for (final Workspace workspace : workspaces.list(subject)) {
                reply.addEntries(entry(workspace, false));
            }
        } else if (themes != null && THEME_RESOURCE.equals(list.getResource())) {
            // A blank trusted app id must NOT resolve as a successful empty list: the client's
            // loadUserThemes() treats an empty result as "no saved themes", marks itself loaded, and never
            // retries — hiding the user's themes for the whole session. Refuse the frame instead so the
            // client sees a failure it can retry. (The MetadataService init reorder makes this unlikely,
            // but "unlikely" is not "impossible", and the silent-loss mode is the bad one.)
            if (trustedAppId.get().isBlank()) {
                return null;
            }
            // Themes are few + small, so the listing carries the full document — the client theme store
            // needs the complete definitions to populate the picker (theme-engine.md).
            for (final ThemeDoc theme : themes.list(subject, trustedAppId.get())) {
                reply.addEntries(entry(theme, true));
            }
        } else if (settings != null && SETTINGS_RESOURCE.equals(list.getResource())) {
            // Settings documents are few (global + one per app) + small, so the listing carries the full
            // body — the client hydrates its whole settings cascade from this one round trip at login.
            for (final SettingDoc doc : settings.list(subject)) {
                // Filter to the scopes this session may address: a stored document for some OTHER app
                // (e.g. written before this boundary existed) must not leak into the cascade.
                if (isAddressableSettingsScope(doc.id(), trustedAppId)) {
                    reply.addEntries(entry(doc, true));
                }
            }
        }
        return reply.build();
    }

    /** The {@code WS_RESULT} for a {@code WS_DELETE}: always empty, the delete being idempotent. */
    WsResult delete(final String subject, final Supplier<String> trustedAppId, final WsDelete del) {
        final WsResult.Builder reply = WsResult.newBuilder().setResource(del.getResource());
        if (workspaces != null && WORKSPACE_RESOURCE.equals(del.getResource())) {
            workspaces.delete(subject, del.getId()); // idempotent; empty result either way
        } else if (themes != null && THEME_RESOURCE.equals(del.getResource()) && !trustedAppId.get().isBlank()) {
            themes.delete(subject, trustedAppId.get(), del.getId()); // idempotent
        } else if (settings != null && SETTINGS_RESOURCE.equals(del.getResource())
                && isAddressableSettingsScope(del.getId(), trustedAppId)) {
            settings.delete(subject, del.getId()); // idempotent
        }
        return reply.build();
    }

    /**
     * Whether a settings scope-path id is one this session may address.
     *
     * <p>Settings persist one document per scope path — {@code global} or {@code app:<appId>}. The id is
     * client-supplied, so without this check a client could read, overwrite, or delete {@code app:anything}
     * within its own subject, and a LIST would return every app's settings for that user. Only the
     * server's ACTIVE app is addressable, for the same reason theme storage is scoped by the trusted app
     * id: the client does not get to choose which app's state it touches.
     *
     * <p>Cross-USER isolation is separately guaranteed by {@code session.subject()}; this is the
     * cross-APP boundary.
     */
    private static boolean isAddressableSettingsScope(final String id, final Supplier<String> trustedAppId) {
        if ("global".equals(id)) {
            return true;
        }
        final String app = trustedAppId.get();
        if (app.isBlank()) {
            return false;   // no trusted app ⇒ only `global` is addressable (handled above)
        }
        // The client encodes the id with encodeURIComponent; URLEncoder is form-encoding and differs for a
        // few characters, so accept BOTH forms rather than locking out a legitimate id on an encoding
        // mismatch. App ids are a restricted charset anyway, so in practice these coincide.
        final String raw = "app:" + app;
        final String encoded = "app:" + URLEncoder.encode(app, StandardCharsets.UTF_8);
        return raw.equals(id) || encoded.equals(id);
    }

    private static WsEntry entry(final Workspace workspace, final boolean includeDocument) {
        final WsEntry.Builder entry = WsEntry.newBuilder()
                .setId(workspace.id())
                .setName(workspace.name())
                .setRevision(workspace.revision())
                .setModifiedMs(workspace.modifiedMs());
        if (includeDocument) {
            entry.setDocument(workspace.document());
        }
        return entry.build();
    }

    private static WsEntry entry(final ThemeDoc theme, final boolean includeDocument) {
        final WsEntry.Builder entry = WsEntry.newBuilder()
                .setId(theme.id())
                .setName(theme.name())
                .setRevision(theme.revision())
                .setModifiedMs(theme.modifiedMs());
        if (includeDocument) {
            entry.setDocument(theme.documentJson());
        }
        return entry.build();
    }

    private static WsEntry entry(final SettingDoc doc, final boolean includeDocument) {
        final WsEntry.Builder entry = WsEntry.newBuilder()
                .setId(doc.id())
                .setName(doc.name())
                .setRevision(doc.revision())
                .setModifiedMs(doc.modifiedMs());
        if (includeDocument) {
            entry.setDocument(doc.documentJson());
        }
        return entry.build();
    }
}
