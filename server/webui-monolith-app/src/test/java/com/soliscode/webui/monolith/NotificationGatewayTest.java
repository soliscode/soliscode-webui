package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.monolith.notification.NotificationEvent;
import com.soliscode.webui.monolith.notification.Severity;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.BusNotificationAction;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The UI-server adapt of a bus notification (issue #52): a notification arriving from a remote adapter maps
 * to a domain event that PRESERVES the adapter-stamped id + timestamp (never re-stamped) so an at-least-once
 * redelivery dedupes on id; an unknown severity name degrades to INFO (forward-compat).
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
}
