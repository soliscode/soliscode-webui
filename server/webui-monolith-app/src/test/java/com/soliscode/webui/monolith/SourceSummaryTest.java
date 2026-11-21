/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The auth-failure window's source summary (ADR-0053 D6). */
class SourceSummaryTest {

    @Test
    void countsAreExactAndOrderedLargestFirstWithTiesByAddress() {
        final SourceSummary summary = new SourceSummary();
        for (int i = 0; i < 3; i++) {
            summary.add("203.0.113.9");
        }
        summary.add("198.51.100.7");
        summary.add("198.51.100.8");
        summary.add("");
        summary.add(SourceAddress.INVALID);

        final SourceSummary.Snapshot window = summary.drain();
        assertEquals(5, window.distinct());
        assertFalse(window.saturated());
        assertEquals(List.of(
                new SourceSummary.Entry("203.0.113.9", 3, 0),
                new SourceSummary.Entry("", 1, 0),             // "" sorts first among the ties
                new SourceSummary.Entry("198.51.100.7", 1, 0),
                new SourceSummary.Entry("198.51.100.8", 1, 0),
                new SourceSummary.Entry(SourceAddress.INVALID, 1, 0)), window.top());
    }

    @Test
    void onlyTheTopFiveAreKept() {
        final SourceSummary summary = new SourceSummary();
        for (int i = 0; i < 9; i++) {
            summary.add("10.0.0." + i);
        }
        final SourceSummary.Snapshot window = summary.drain();
        assertEquals(9, window.distinct());
        assertEquals(SourceSummary.TOP, window.top().size());
    }

    @Test
    void aHeavyHitterArrivingAfterTheTableIsFullIsStillTheTopSource() {
        // The attack D6 is for: fill every counter from cheap addresses, then fail at volume from one more.
        // First-come tracking never sees it; Space-Saving evicts a minimum and keeps it.
        final SourceSummary summary = new SourceSummary();
        for (int i = 0; i < SourceSummary.CAPACITY; i++) {
            summary.add("2001:db8::" + Integer.toHexString(i));
        }
        for (int i = 0; i < 500; i++) {
            summary.add("203.0.113.9");
        }

        final SourceSummary.Snapshot window = summary.drain();
        assertTrue(window.saturated());
        assertEquals(SourceSummary.CAPACITY, window.distinct());
        final SourceSummary.Entry top = window.top().get(0);
        assertEquals("203.0.113.9", top.address());
        assertEquals(501, top.count(), "it inherited the evicted minimum's 1");
        assertEquals(1, top.error());
        assertEquals(500, top.count() - top.error(), "the guaranteed floor is exactly its own failures");
    }

    @Test
    void drainingStartsAFreshWindow() {
        final SourceSummary summary = new SourceSummary(2);
        summary.add("a.1");
        summary.add("a.2");
        summary.add("a.3");
        assertTrue(summary.drain().saturated());
        assertTrue(summary.isEmpty());

        summary.add("a.4");
        final SourceSummary.Snapshot next = summary.drain();
        assertFalse(next.saturated());
        assertEquals(List.of(new SourceSummary.Entry("a.4", 1, 0)), next.top());
    }
}
