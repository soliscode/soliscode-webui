package com.soliscode.webui.monolith;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Bounded ring of already-sent frames retained for session resume (doc 08 §"Sequencing, resume, gap
 * detection"). Frames keep their original session-scoped {@code seq} so a reconnecting client gets a
 * byte-for-byte replay of what it missed. When the buffer overflows its cap the oldest frames are
 * evicted and {@link #evictedThrough()} advances; a client whose last processed seq predates that
 * watermark has a <b>gap</b> ({@link #covers}) and must re-subscribe.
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
    /** Highest seq that has been evicted; a client at or below this has lost replayable frames. */
    private long evictedThrough;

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
            evictedThrough = Math.max(evictedThrough, evicted.seq());
        }
    }

    /**
     * Whether a client that last processed {@code lastSeq} can resume continuously: true iff no frame
     * it still needs (seq &gt; lastSeq) has been evicted, i.e. everything evicted is already in hand.
     */
    boolean covers(final long lastSeq) {
        return lastSeq >= evictedThrough;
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

    long evictedThrough() {
        return evictedThrough;
    }

    int size() {
        return frames.size();
    }
}
