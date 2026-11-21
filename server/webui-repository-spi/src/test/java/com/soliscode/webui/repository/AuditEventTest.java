/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditEventTest {

    @Test
    void carriesAllFieldsAndHasValueEquality() {
        final UUID id = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        final AuditEvent event =
                new AuditEvent(id, 1L, 2L, "user-1", "s-1", "198.51.100.7", "app", "panel.open",
                        AuditSeverity.INFO, "{}");

        assertEquals(id, event.id());
        assertEquals(1L, event.tsMicros());
        assertEquals(2L, event.serverTsMicros());
        assertEquals("user-1", event.userId());
        assertEquals("s-1", event.sessionId());
        assertEquals("198.51.100.7", event.sourceIp());
        assertEquals("app", event.appId());
        assertEquals("panel.open", event.action());
        assertEquals(AuditSeverity.INFO, event.severity());
        assertEquals("{}", event.detailJson());

        final AuditEvent same =
                new AuditEvent(id, 1L, 2L, "user-1", "s-1", "198.51.100.7", "app", "panel.open",
                        AuditSeverity.INFO, "{}");
        assertEquals(event, same);
        assertEquals(event.hashCode(), same.hashCode());
        assertTrue(event.toString().contains("panel.open"));
    }

    @Test
    void severityHasTheFourLevels() {
        assertEquals(4, AuditSeverity.values().length);
        assertEquals(AuditSeverity.CRITICAL, AuditSeverity.valueOf("CRITICAL"));
    }
}
