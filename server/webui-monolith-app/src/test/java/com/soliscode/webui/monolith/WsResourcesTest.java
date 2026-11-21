/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.generated.v1.WsDelete;
import com.soliscode.webui.protocol.generated.v1.WsEntry;
import com.soliscode.webui.protocol.generated.v1.WsGet;
import com.soliscode.webui.protocol.generated.v1.WsList;
import com.soliscode.webui.protocol.generated.v1.WsPut;
import com.soliscode.webui.protocol.generated.v1.WsResult;
import com.soliscode.webui.repository.SettingDoc;
import com.soliscode.webui.repository.SettingsRepository;
import com.soliscode.webui.repository.ThemeDoc;
import com.soliscode.webui.repository.ThemeRepository;

import ch.qos.logback.classic.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The owner-scoped {@code WS_*} replies without a socket: the trusted-app boundary (the fakes ignore the
 * subject, whose boundary the socket tests below cover), the startup window in which a service is still
 * null, and the kinds this server does not serve. The round trips over a real socket are {@code
 * SwpWorkspaceIntegrationTest}, {@code SwpThemeIntegrationTest} and {@code SwpSettingsIntegrationTest}.
 */
class WsResourcesTest {

    private static final String ALICE = "alice";
    private static final String THEME = "{\"tokens\":{}}";
    private static final Supplier<String> APP = () -> "market app";
    private static final Supplier<String> NO_APP = () -> "";

    private final MapThemes themeRows = new MapThemes();
    private final MapSettings settingRows = new MapSettings();
    private final WsResources served = new WsResources(new WorkspaceService(), new ThemeService(themeRows),
            new SettingsService(settingRows));
    private final WsResources none = new WsResources(null, null, null);

    private static WsGet get(final String resource, final String id) {
        return WsGet.newBuilder().setResource(resource).setId(id).build();
    }

    private static WsPut put(final String resource, final String id, final String document) {
        return WsPut.newBuilder().setResource(resource).setId(id).setName("n").setDocument(document).build();
    }

    private static WsList list(final String resource) {
        return WsList.newBuilder().setResource(resource).build();
    }

    private static WsDelete delete(final String resource, final String id) {
        return WsDelete.newBuilder().setResource(resource).setId(id).build();
    }

    private static List<String> ids(final WsResult result) {
        return result.getEntriesList().stream().map(WsEntry::getId).toList();
    }

    /** Every kind round-trips for its owner; a workspace listing carries no document, the other two do. */
    @Test
    void eachKindIsStoredReadListedAndDeleted() {
        for (final String[] kind : new String[][] {{"workspace", "w1"}, {"theme", "t1"}, {"settings", "global"}}) {
            final String resource = kind[0];
            final String id = kind[1];
            final WsResult stored = served.put(ALICE, APP, put(resource, id, THEME));
            assertEquals(resource, stored.getResource());
            assertEquals(List.of(id), ids(stored), resource);
            assertEquals(THEME, served.get(ALICE, APP, get(resource, id)).getEntries(0).getDocument(), resource);
            final WsResult listed = served.list(ALICE, APP, list(resource));
            assertEquals(List.of(id), ids(listed), resource);
            assertEquals("workspace".equals(resource) ? "" : THEME, listed.getEntries(0).getDocument(), resource);
            assertEquals(0, served.delete(ALICE, APP, delete(resource, id)).getEntriesCount(), resource);
            assertEquals(List.of(), ids(served.get(ALICE, APP, get(resource, id))), resource + " is gone");
        }
    }

    /** The startup window: a service not up yet serves its kind as unknown — empty, never an error. */
    @Test
    void aServiceNotUpYetServesItsKindAsUnknown() {
        for (final String resource : List.of("workspace", "theme", "settings", "layout")) {
            assertEquals(resource, none.get(ALICE, APP, get(resource, "global")).getResource());
            assertEquals(0, none.get(ALICE, APP, get(resource, "global")).getEntriesCount(), resource);
            assertEquals(0, none.put(ALICE, APP, put(resource, "global", THEME)).getEntriesCount(), resource);
            assertEquals(0, none.list(ALICE, APP, list(resource)).getEntriesCount(), resource);
            assertEquals(0, none.delete(ALICE, APP, delete(resource, "global")).getEntriesCount(), resource);
        }
        assertEquals(0, served.list(ALICE, APP, list("layout")).getEntriesCount(), "an unknown kind, served");
    }

    /**
     * A themes listing with no trusted app is REFUSED (null), not answered empty — an empty answer would
     * latch "no saved themes" client-side. Get, put and delete of a theme reach no store without one.
     */
    @Test
    void withNoTrustedAppAThemeReachesNoStoreAndItsListingIsRefused() {
        served.put(ALICE, APP, put("theme", "t1", THEME));
        assertNull(served.list(ALICE, NO_APP, list("theme")));
        assertEquals(0, served.get(ALICE, NO_APP, get("theme", "t1")).getEntriesCount());
        assertEquals(0, served.put(ALICE, NO_APP, put("theme", "t2", THEME)).getEntriesCount());
        served.delete(ALICE, NO_APP, delete("theme", "t1"));
        assertEquals(List.of("t1"), ids(served.list(ALICE, APP, list("theme"))), "nothing stored, nothing deleted");
    }

    /**
     * Settings: {@code global} always, and the TRUSTED app's scope in either encoding; never another app's,
     * and with no trusted app only {@code global} — the cross-app boundary.
     */
    @Test
    void settingsReachGlobalAndTheTrustedAppsScopeOnly() {
        for (final String id : List.of("global", "app:market app", "app:market+app")) {
            assertEquals(List.of(id), ids(served.put(ALICE, APP, put("settings", id, "{}"))), id);
        }
        assertEquals(0, served.put(ALICE, APP, put("settings", "app:other", "{}")).getEntriesCount());
        assertEquals(0, served.put(ALICE, NO_APP, put("settings", "app:", "{}")).getEntriesCount());
        assertEquals(0, served.get(ALICE, APP, get("settings", "app:other")).getEntriesCount());
        assertEquals(List.of("app:market app"), ids(served.get(ALICE, APP, get("settings", "app:market app"))));

        // A row for another app, written before the boundary existed, does not leak into the cascade.
        settingRows.rows.put("app:other", new SettingDoc("app:other", "n", "{}", 1L, 1L));
        assertEquals(List.of("global", "app:market app", "app:market+app"),
                ids(served.list(ALICE, APP, list("settings"))));
        assertEquals(List.of("global"), ids(served.list(ALICE, NO_APP, list("settings"))));

        served.delete(ALICE, APP, delete("settings", "app:other"));
        served.delete(ALICE, NO_APP, delete("settings", "app:market app"));
        assertTrue(settingRows.rows.containsKey("app:other"), "another app's row is not deletable from here");
        assertTrue(settingRows.rows.containsKey("app:market app"), "nor the app's own without a trusted app");
    }

    /** A blank id is never stored, and a served kind's rejection logs its id escaped, on one line. */
    @Test
    void aBlankIdIsNeverStoredAndARejectedPutIsLogged() {
        for (final String resource : List.of("workspace", "theme", "settings")) {
            assertEquals(0, served.put(ALICE, APP, put(resource, "", THEME)).getEntriesCount(), resource);
        }
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class, Level.DEBUG)) {
            assertEquals(0, served.put(ALICE, APP, put("theme", "t\n1", "[]")).getEntriesCount());
            assertEquals(0, served.put(ALICE, APP, put("layout", "x", "{}")).getEntriesCount());
            assertEquals(List.of("DEBUG WS_PUT theme rejected (resource limit or content) for id \"t\\u000A1\""),
                    captured.lines().stream().filter(l -> l.contains("WS_PUT")).toList(),
                    "the refused theme is logged; the kind this server does not serve is not");
        }
    }

    /** Themes, keyed by app then id: enough of a store to observe what reaches it. */
    private static final class MapThemes implements ThemeRepository {
        private final Map<String, ThemeDoc> rows = new LinkedHashMap<>();

        @Override
        public List<ThemeDoc> list(final String userId, final String appId) {
            return new ArrayList<>(rows.values());
        }

        @Override
        public Optional<ThemeDoc> get(final String userId, final String appId, final String themeId) {
            return Optional.ofNullable(rows.get(themeId));
        }

        @Override
        public Optional<ThemeDoc> put(final String userId, final String appId, final ThemeDoc theme) {
            rows.put(theme.id(), theme);
            return Optional.of(theme);
        }

        @Override
        public void delete(final String userId, final String appId, final String themeId) {
            rows.remove(themeId);
        }

        @Override
        public void clearAll() {
            rows.clear();
        }
    }

    /** Settings documents by scope path. */
    private static final class MapSettings implements SettingsRepository {
        private final Map<String, SettingDoc> rows = new LinkedHashMap<>();

        @Override
        public List<SettingDoc> list(final String userId) {
            return new ArrayList<>(rows.values());
        }

        @Override
        public Optional<SettingDoc> get(final String userId, final String id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public Optional<SettingDoc> put(final String userId, final SettingDoc document) {
            rows.put(document.id(), document);
            return Optional.of(document);
        }

        @Override
        public void delete(final String userId, final String id) {
            rows.remove(id);
        }

        @Override
        public void clearAll() {
            rows.clear();
        }
    }
}
