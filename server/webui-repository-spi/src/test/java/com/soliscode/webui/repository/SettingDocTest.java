/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link SettingDoc} is the owner-scoped settings-document record carried by the {@code settings} WS_*
 * resource (issue #54). It has no behaviour of its own — the server stores {@code documentJson} verbatim
 * — so this just pins the field mapping (and that {@code name} is a carried-but-unused label: settings
 * documents are addressed by their scope-path {@code id}, not a human name).
 */
class SettingDocTest {

    @Test
    void carriesTheScopePathIdRevisionAndOpaqueBody() {
        final SettingDoc doc = new SettingDoc("app:market-app", "", "{\"grid.rows\":40}", 3L, 1700L);
        assertEquals("app:market-app", doc.id());
        assertEquals("", doc.name());
        assertEquals("{\"grid.rows\":40}", doc.documentJson());
        assertEquals(3L, doc.revision());
        assertEquals(1700L, doc.modifiedMs());
    }
}
