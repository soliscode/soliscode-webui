/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.BusNotificationAction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Round-trips a {@link BusNotification} through the bus Protobuf and rejects malformed / blank-id input. */
class BusNotificationCodecTest {

    @Test
    void roundTripsAllFieldsAndActions() {
        final BusNotification original = new BusNotification("n1", "src.x", "WARNING", "Fill", "AAPL x100",
                "notification.fill",
                List.of(new BusNotificationAction("open-panel", "View", "panel.blotter")), 42L);

        final BusNotification back = BusNotificationCodec.decode(BusNotificationCodec.encode(original));

        assertEquals("n1", back.id());
        assertEquals("src.x", back.sourceId());
        assertEquals("WARNING", back.severity());
        assertEquals("Fill", back.title());
        assertEquals("AAPL x100", back.body());
        assertEquals("notification.fill", back.eventClass());
        assertEquals(42L, back.tsMicros());
        assertEquals(1, back.actions().size());
        assertEquals("panel.blotter", back.actions().get(0).target());
    }

    @Test
    void rejectsMalformedBytes() {
        // field 1 (id), length-delimited, declared length 5 but no bytes follow → truncated.
        assertThrows(IllegalArgumentException.class,
                () -> BusNotificationCodec.decode(new byte[] {0x0A, 0x05}));
    }

    @Test
    void rejectsABlankId() {
        // A proto3 all-default message decodes to a blank id, which would defeat client dedupe.
        final byte[] blankId = BusNotificationCodec.encode(
                new BusNotification("", "s", "INFO", "t", "b", "e", List.of(), 1L));
        assertThrows(IllegalArgumentException.class, () -> BusNotificationCodec.decode(blankId));
    }
}
