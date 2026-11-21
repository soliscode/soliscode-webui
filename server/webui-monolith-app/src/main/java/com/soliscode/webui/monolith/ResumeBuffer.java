/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded ring of already-sent frames retained for session resume (doc 08 §"Sequencing, resume, gap
 * detection"). Frames keep their original session-scoped {@code seq} so a reconnecting client gets a
 * byte-for-byte replay of what it missed. When the buffer overflows its cap the oldest frames are
 * evicted; the eviction watermark is tracked <b>per stream</b> ({@link #covers}) so a busy
 * subscription overflowing the buffer doesn't spuriously gap an unrelated, quiet one.
 *
 * <p>Not thread-safe: the owning {@link ResumableSession} calls every method under its send lock.
 */
final class ResumeBuffer {

    /** One retained frame: its session seq, the stream it belongs to (0 = control), encoded bytes. */
    @SuppressWarnings("ArrayRecordComponent") // Internal holder; equals/hashCode are never used.
    record SentFrame(long seq, int subId, byte[] bytes) {}

    private final Deque<SentFrame> frames = new ArrayDeque<>();
    private final int maxFrames;
    private final long maxBytes;
    private long bytes;
    /** Per stream: the highest seq evicted; a client at or below it has lost replayable frames. */
    private final Map<Integer, Long> evictedBySub = new HashMap<>();

    ResumeBuffer(final int frameCap, final long byteCap) {
        this.maxFrames = Math.max(1, frameCap);
        this.maxBytes = Math.max(1, byteCap);
    }

    /** Appends a sent frame, evicting the oldest until back within the count + byte caps. */
    void append(final SentFrame frame) {
        frames.addLast(frame);
        bytes += frame.bytes().length;
        while (frames.size() > maxFrames || (bytes > maxBytes && frames.size() > 1)) {
            final SentFrame evicted = frames.removeFirst();
            bytes -= evicted.bytes().length;
            evictedBySub.merge(evicted.subId(), evicted.seq(), Math::max);
        }
    }

    /**
     * Whether {@code subId} can resume continuously for a client that last processed {@code lastSeq}:
     * true iff no frame it still needs (seq &gt; lastSeq) on that stream has been evicted.
     */
    boolean covers(final int subId, final long lastSeq) {
        return lastSeq >= evictedBySub.getOrDefault(subId, 0L);
    }

    /** Buffered frames for {@code subId} with seq &gt; {@code lastSeq}, in send order (for replay). */
    List<SentFrame> replay(final int subId, final long lastSeq) {
        final List<SentFrame> out = new ArrayList<>();
        for (final SentFrame frame : frames) {
            if (frame.subId() == subId && frame.seq() > lastSeq) {
                out.add(frame);
            }
        }
        return out;
    }

    /** The highest evicted seq for a stream (0 if none) — exposed for tests. */
    long evictedThrough(final int subId) {
        return evictedBySub.getOrDefault(subId, 0L);
    }

    int size() {
        return frames.size();
    }
}
