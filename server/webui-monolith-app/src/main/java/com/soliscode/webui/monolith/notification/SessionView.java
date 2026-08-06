package com.soliscode.webui.monolith.notification;

import java.util.Set;

/**
 * The fan-out's view of a connected session (the monolith adapts {@code ResumableSession} to this; tests
 * use a fake). Decouples the {@link NotificationService} from the session implementation so it can move
 * to a dedicated module later. {@link #deliver} is invoked on the session's mailbox thread, in order.
 */
public interface SessionView {
    String sessionId();

    String subject();

    Set<String> roles();

    String appId();

    /** Whether the session is attached and can receive a push now (detached sessions are skipped). */
    boolean active();

    /** Encode + send the notification to this session. Called serially per session (ordered). */
    void deliver(NotificationEvent event);

    /**
     * Tell this session its mailbox lost {@code droppedCount} deliveries so far (#51): sent out-of-band
     * (never through the droppable mailbox), on the delivery executor. The implementation owns the
     * compatibility gate — a session that negotiated {@code < 1.15} must never receive the push.
     */
    void notifyGap(long droppedCount);
}
