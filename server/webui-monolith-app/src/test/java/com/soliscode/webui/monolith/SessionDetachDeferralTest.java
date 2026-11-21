/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.Session;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Pong;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A socket write that fails closes the socket ON THE WRITING THREAD (#245): Tomcat's blocking send
 * calls {@code doClose} on a timeout, interrupt or I/O error, and that runs {@code @OnClose} inline —
 * inside the session's {@code sendLock}. {@code detach} takes {@code lifecycleLock}, which is ordered
 * before {@code sendLock}, so the detach must be deferred, not run.
 *
 * <p>The stub socket does what Tomcat does: its {@code sendBinary} runs the close path, then throws.
 * The retention executor is a queue this test drains by hand, so "deferred" is observed as an ORDER —
 * still bound when the write returns, detached only once the queued task runs — not as a timing.
 */
class SessionDetachDeferralTest {

    private final List<Runnable> queued = new ArrayList<>();
    private final ScheduledThreadPoolExecutor retention = new ScheduledThreadPoolExecutor(1) {
        @Override
        public void execute(final Runnable command) {
            queued.add(command);
        }
    };
    private ResumableSession session;

    @AfterEach
    void tearDown() {
        if (session != null) {
            session.endNow();
        }
        retention.shutdownNow();
    }

    /**
     * Two mutations, both red: detach INLINE → the entry guard throws inside the close callback (the
     * {@code callbackFailures} assertion); and detach inline with the guard removed too → no throw,
     * but the session is already detached when the write returns (the {@code isCurrent} assertion).
     */
    @Test
    void aCloseRaisedByAFailedWriteIsDetachedAfterTheWriteNotInsideIt() {
        final MockEnvironment env = new MockEnvironment();
        // Reuse the live instance if a Spring context already made one: constructing SessionLimits
        // replaces a static that SwpEndpoint reads, and must not change another test's limits.
        final SessionLimits limits = SessionLimits.instance() != null
                ? SessionLimits.instance() : new SessionLimits(env);
        final SwpFrameMetrics metrics = new SwpFrameMetrics(new SimpleMeterRegistry());
        final SessionManager manager = new SessionManager(env, null, limits, metrics, retention);
        session = new ResumableSession("s-test", "r-test",
                new AuthPrincipal("alice", "alice", Set.of(), SessionClaimValues.NONE),
                null, limits, null, 16, 1 << 20, metrics);

        final List<Throwable> callbackFailures = new ArrayList<>();
        final boolean[] open = {true};
        final Session[] socket = new Session[1];
        final RemoteEndpoint.Basic remote = proxy(RemoteEndpoint.Basic.class, (method, args) -> {
            if ("sendBinary".equals(method.getName())) {
                // As Tomcat does on a failed blocking send: close (running @OnClose inline), then throw.
                open[0] = false;
                try {
                    manager.detach(session, socket[0]);
                } catch (final RuntimeException e) {
                    callbackFailures.add(e);
                }
                throw new IOException("induced write failure");
            }
            return null;
        });
        socket[0] = proxy(Session.class, (method, args) -> switch (method.getName()) {
            case "isOpen" -> open[0];
            case "getBasicRemote" -> remote;
            case "getId" -> "ws-test";
            // Never null on a container's session; bind reads the source address from it (#352).
            case "getUserProperties" -> Map.of();
            default -> null;
        });
        session.bind(socket[0], 0);

        assertThrows(UncheckedIOException.class,
                () -> session.send(0, MsgType.MSG_TYPE_PONG, Pong.getDefaultInstance()));

        assertEquals(List.of(), callbackFailures, "the close callback must not detach inside the write");
        assertTrue(session.isCurrent(socket[0]), "still bound when the write returns: the detach is deferred");
        assertEquals(1, queued.size(), "exactly one deferred detach");
        queued.remove(0).run();
        assertFalse(session.isCurrent(socket[0]), "detached once the deferred task runs");
    }

    /** The guard itself: a detach reached holding {@code sendLock} is refused, naming the rule. */
    @Test
    void aDetachInsideAWriteIsRefused() {
        final IllegalStateException e = assertThrows(IllegalStateException.class, () -> {
            final Object sendLock = new Object();
            synchronized (sendLock) {
                SessionLockOrder.requireNotWriting(sendLock, "s-test");
            }
        });
        assertTrue(e.getMessage().contains("detach inside a socket write"), e.getMessage());
        SessionLockOrder.requireNotWriting(new Object(), "s-test");   // outside a write: allowed
    }

    @FunctionalInterface
    private interface Handler {
        Object handle(Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(final Class<T> type, final Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (self, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(self);
                            case "equals" -> self == args[0];
                            default -> type.getSimpleName() + "@stub";
                        };
                    }
                    try {
                        return handler.handle(method, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
    }
}
