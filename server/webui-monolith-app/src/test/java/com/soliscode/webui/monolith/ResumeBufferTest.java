/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.monolith.ResumeBuffer.SentFrame;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The resume-buffer eviction + per-stream gap-watermark logic (doc 08 §resume; M2.10 gate). */
class ResumeBufferTest {

    private static SentFrame frame(final long seq, final int subId) {
        return new SentFrame(seq, subId, new byte[] {(byte) seq});
    }

    @Test
    void coversEverythingWhileWithinCapacity() {
        final ResumeBuffer buffer = new ResumeBuffer(10, 1_000);
        for (long seq = 1; seq <= 5; seq++) {
            buffer.append(frame(seq, 7));
        }
        assertEquals(0, buffer.evictedThrough(7));
        // A client at any processed seq (even 0 = brand new) is still fully covered.
        assertTrue(buffer.covers(7, 0));
        assertTrue(buffer.covers(7, 3));
    }

    @Test
    void evictsOldestAndReportsGapPastTheWatermark() {
        final ResumeBuffer buffer = new ResumeBuffer(3, 1_000);
        for (long seq = 1; seq <= 6; seq++) {
            buffer.append(frame(seq, 7));
        }
        // Cap 3 ⇒ seqs 1..3 evicted, 4..6 retained; watermark = 3.
        assertEquals(3, buffer.size());
        assertEquals(3, buffer.evictedThrough(7));
        // A client that had only seq 2 lost 3 (evicted) ⇒ gap. One that had 3 is still continuous.
        assertFalse(buffer.covers(7, 2));
        assertTrue(buffer.covers(7, 3));
        assertTrue(buffer.covers(7, 6));
    }

    @Test
    void evictsOnTheByteCapToo() {
        // Each frame is 1 byte; a 2-byte cap keeps at most ~2 frames regardless of the count cap.
        final ResumeBuffer buffer = new ResumeBuffer(100, 2);
        for (long seq = 1; seq <= 5; seq++) {
            buffer.append(frame(seq, 7));
        }
        assertTrue(buffer.size() <= 2);
        assertFalse(buffer.covers(7, 2));
    }

    @Test
    void watermarkIsPerStreamSoABusySubDoesNotGapAQuietOne() {
        final ResumeBuffer buffer = new ResumeBuffer(2, 1_000);
        buffer.append(frame(1, 7)); // quiet sub 7, last update seq 1
        buffer.append(frame(2, 8)); // busy sub 8 floods the buffer
        buffer.append(frame(3, 8));
        buffer.append(frame(4, 8));
        // Sub 7's only frame (seq 1) was evicted, but a client that processed it (lastSeq 1) needs
        // nothing after it ⇒ still continuous despite sub 8 overflowing the buffer. A client that
        // never saw sub 8 (lastSeq 0) lost its evicted seq-2 frame ⇒ gapped; one at seq 2 is fine.
        assertTrue(buffer.covers(7, 1));
        assertFalse(buffer.covers(8, 0));
        assertTrue(buffer.covers(8, 2));
    }

    @Test
    void replayReturnsOnlyTheSubsFramesAfterLastSeqInOrder() {
        final ResumeBuffer buffer = new ResumeBuffer(10, 1_000);
        buffer.append(frame(1, 7));
        buffer.append(frame(2, 8));
        buffer.append(frame(3, 7));
        buffer.append(frame(4, 7));
        final List<SentFrame> replay = buffer.replay(7, 1);
        assertEquals(List.of(3L, 4L), replay.stream().map(SentFrame::seq).toList());
    }
}
