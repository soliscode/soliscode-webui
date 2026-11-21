/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.monolith.notification.NotificationEvent;
import com.soliscode.webui.monolith.notification.Severity;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.BusNotificationAction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The UI-server adapt of a bus notification (issue #52): a notification arriving from a remote adapter maps
 * to a domain event that PRESERVES the adapter-stamped id + timestamp (never re-stamped) so an at-least-once
 * redelivery dedupes on id; an unknown severity name degrades to INFO (forward-compat). Also pins the
 * NOTIFICATION_GAP compatibility gate (doc 08 §Notification recovery, #51).
 */
class NotificationGatewayTest {

    @Test
    void toEventPreservesTheAdapterStampedIdAndTimestamp() {
        final BusNotification bus = new BusNotification("bus-id-1", "src.x", "ERROR", "Title", "Body",
                "notification.fill", List.of(new BusNotificationAction("command", "Do", "cmd.x")), 777L);

        final NotificationEvent event = NotificationGateway.toEvent(bus, "market-app");

        assertEquals("bus-id-1", event.id()); // the bus id, NOT a fresh UUID
        assertEquals(777L, event.tsMicros());
        assertEquals(Severity.ERROR, event.severity());
        assertEquals("Title", event.title());
        assertEquals("notification.fill", event.eventClass());
        assertEquals("market-app", event.appId());
        assertEquals(1, event.actions().size());
        assertEquals("cmd.x", event.actions().get(0).target());
    }

    @Test
    void anUnknownSeverityNameDegradesToInfo() {
        final BusNotification bus =
                new BusNotification("id", "src", "PANIC", "T", "B", "e", List.of(), 1L);
        assertEquals(Severity.INFO, NotificationGateway.toEvent(bus, "app").severity());
    }

    @Test
    void gapPushRequiresTheRecoveryMinor() {
        // The unsolicited push goes only to sessions that negotiated >= 1.15 — an older client's codec
        // rejects an unknown MsgType, so pushing at it would break the session it is meant to heal (#51).
        assertFalse(NotificationGateway.gapCapable(0), "pre-capability HELLO never gets the push");
        assertFalse(NotificationGateway.gapCapable(14), "a 1.14 client cannot decode MsgType 71");
        assertTrue(NotificationGateway.gapCapable(15), "the introducing minor");
        assertTrue(NotificationGateway.gapCapable(16), "and every later minor (additive)");
    }

    /**
     * Every severity keeps its level across both mappings: a plugin's into the domain's, and the domain's
     * onto the wire. A level that fell through to another would raise a CRITICAL as something calmer.
     */
    @Test
    void everySeverityKeepsItsLevelFromThePluginToTheWire() {
        assertEquals(NotificationSeverity.values().length, Severity.values().length);
        for (final NotificationSeverity spi : NotificationSeverity.values()) {
            final Severity domain = NotificationGateway.fromSpi(spi);
            assertEquals(spi.name(), domain.name());
            assertEquals("SEVERITY_" + spi.name(), NotificationGateway.toProtoSeverity(domain).name());
        }
    }
}
