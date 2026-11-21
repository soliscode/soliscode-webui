/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.util.EnumMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaneWriterTest {

    @Test
    void ackBeatsAFullDataQueue() {
        // DATA lane capped at 2; fill it, then an ACK must still enqueue and drain first (D1/L5).
        final LaneWriter<String> writer = new LaneWriter<>(Map.of(Lane.DATA, 2));
        assertTrue(writer.offer(Lane.DATA, "d1"));
        assertTrue(writer.offer(Lane.DATA, "d2"));
        assertTrue(writer.isFull(Lane.DATA));
        assertFalse(writer.offer(Lane.DATA, "d3"), "full DATA lane must reject, not grow (D3)");

        assertTrue(writer.offer(Lane.COMMAND_ACK, "ack"));
        assertEquals("ack", writer.poll(), "ack preempts the backed-up data lane");
        assertEquals("d1", writer.poll());
        assertEquals("d2", writer.poll());
        assertNull(writer.poll());
        assertTrue(writer.isEmpty());
    }

    @Test
    void drainsInStrictPriorityOrderThenFifoWithinLane() {
        final LaneWriter<String> writer = new LaneWriter<>();
        writer.offer(Lane.DATA, "data-1");
        writer.offer(Lane.DATA, "data-2");
        writer.offer(Lane.SNAPSHOT, "snap");
        writer.offer(Lane.CONTROL, "ctrl");
        writer.offer(Lane.COMMAND_ACK, "ack");

        assertEquals("ack", writer.poll());
        assertEquals("ctrl", writer.poll());
        assertEquals("snap", writer.poll());
        assertEquals("data-1", writer.poll());
        assertEquals("data-2", writer.poll());
        assertNull(writer.poll());
    }

    @Test
    void reportsLaneSizeAndEmptiness() {
        final LaneWriter<String> writer = new LaneWriter<>();
        assertTrue(writer.isEmpty());
        writer.offer(Lane.DATA, "x");
        assertEquals(1, writer.size(Lane.DATA));
        assertFalse(writer.isEmpty());
        assertFalse(writer.isFull(Lane.DATA));
    }

    @Test
    void refusesANullCapacityAtConstruction() {
        final Map<Lane, Integer> capacities = new EnumMap<>(Lane.class);
        capacities.put(Lane.DATA, null);

        final NullPointerException e = assertThrows(NullPointerException.class, () -> new LaneWriter<>(capacities));
        assertEquals("capacity for DATA", e.getMessage());
    }

    @Test
    void refusesANullLane() {
        final LaneWriter<String> writer = new LaneWriter<>();

        assertEquals("lane", assertThrows(NullPointerException.class, () -> writer.size(null)).getMessage());
        assertEquals("lane", assertThrows(NullPointerException.class, () -> writer.isFull(null)).getMessage());
        assertEquals("lane", assertThrows(NullPointerException.class, () -> writer.offer(null, "f")).getMessage());
    }
}
