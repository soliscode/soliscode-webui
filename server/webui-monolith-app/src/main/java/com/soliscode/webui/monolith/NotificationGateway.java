/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.monolith.notification.Audience;
import com.soliscode.webui.monolith.notification.DefaultNotificationService;
import com.soliscode.webui.monolith.notification.NotificationAction;
import com.soliscode.webui.monolith.notification.NotificationEvent;
import com.soliscode.webui.monolith.notification.NotificationHistory;
import com.soliscode.webui.monolith.notification.NotificationService;
import com.soliscode.webui.monolith.notification.SessionRegistry;
import com.soliscode.webui.monolith.notification.SessionView;
import com.soliscode.webui.monolith.notification.Severity;
import com.soliscode.webui.plugin.host.PluginNotifications;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Notification;
import com.soliscode.webui.protocol.generated.v1.NotificationGap;
import com.soliscode.webui.protocol.generated.v1.Notifications;
import com.soliscode.webui.transport.spi.BusNotification;

/**
 * Wires the {@link NotificationService} fan-out core into the running monolith: adapts each
 * {@link ResumableSession} to a {@link SessionView} (encoding events to NOTIFICATION frames), resolves
 * audiences over {@link SessionManager}'s live sessions, and releases a session's mailbox on
 * unregister. Producers (system events, plugin intake) call {@link #raise}. Single-app: the audience
 * scope is the active metadata app. Default home is the monolith, ready to move to a session module.
 */
@Component
public final class NotificationGateway {

    /** Minimum negotiated minor for the unsolicited NOTIFICATION_GAP push (doc 08 §Notification recovery). */
    private static final int NOTIFICATION_RECOVERY_MIN_MINOR = 15;
    /** Server cap on a NOTIFICATIONS_GET limit (matches the history's per-principal retention cap). */
    private static final int MAX_RECENT_LIMIT = 200;

    // The SwpEndpoint (a JSR-356 endpoint, not a Spring bean) reaches this via instance() — the same
    // static-holder pattern as AuditGateway and the other endpoint-facing services.
    private static volatile @Nullable NotificationGateway instance;

    private final SessionManager sessions;
    private final MetadataService metadata;
    private final ExecutorService deliveryExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final NotificationService service;

    /**
     * Builds the fan-out over {@code sessionManager}'s live sessions, with the default mailbox depth.
     *
     * @param sessionManager  the sessions audiences are resolved against, and whose close releases a mailbox
     * @param metadataService supplies the active app id, the audience scope
     * @param history         where non-session-audience events are archived, and recent history is read
     */
    public NotificationGateway(final SessionManager sessionManager, final MetadataService metadataService,
            final NotificationHistory history) {
        this.sessions = sessionManager;
        this.metadata = metadataService;
        final SessionRegistry registry = this::liveViews;
        this.service = new DefaultNotificationService(registry, deliveryExecutor,
                DefaultNotificationService.DEFAULT_MAILBOX_CAPACITY, history);
    }

    @PostConstruct
    void register() {
        sessions.addSessionClosedListener(service::forget);
        instance = this;
    }

    @PreDestroy
    void shutdown() {
        instance = null;
        deliveryExecutor.shutdownNow();
    }

    /** The running gateway, for the (non-Spring) SwpEndpoint; null until the context is up and after shutdown. */
    static @Nullable NotificationGateway instance() {
        return instance;
    }

    /**
     * Raise a server-originated notification; resolves the audience and delivers it (ordered per session).
     *
     * @param event the notification; delivered only to active sessions of its {@code appId}
     */
    public void raise(final NotificationEvent event) {
        service.raise(event);
    }

    /**
     * The caller's recent notification history (panel backfill + gap healing, #51) — newest first.
     *
     * @param userId the caller's subject
     * @param roles  the caller's entitlements snapshot
     * @param appId  the application the history is scoped to
     * @param limit  the most events to return (not clamped here; {@code NOTIFICATIONS_GET} clamps it)
     * @return the caller's recent events, newest first
     */
    public List<NotificationEvent> recent(final String userId, final Set<String> roles, final String appId,
            final int limit) {
        return service.recent(userId, roles, appId, limit);
    }

    /**
     * Ends {@code sessionId}'s overflow episode (#51). The endpoint calls this BEFORE reading the
     * history for a NOTIFICATIONS_GET: a drop that lands after the rearm starts a fresh episode and
     * re-signals, so nothing lost between the rearm and the read snapshot ever goes silent — the
     * opposite order would let a drop during the read consume its signal against stale data.
     */
    void healServed(final String sessionId) {
        service.healServed(sessionId);
    }

    /**
     * The NOTIFICATIONS reply payload for a NOTIFICATIONS_GET (#51): the caller's entitlement-scoped
     * recent history (a requested limit of 0 or beyond the server cap clamps to the cap). Pure read —
     * episode state is handled separately by {@link #healServed}, and the caller orders the two.
     */
    Notifications recentAsProto(final String subject, final Set<String> roles, final int requestedLimit) {
        final int limit = requestedLimit <= 0 || requestedLimit > MAX_RECENT_LIMIT
                ? MAX_RECENT_LIMIT
                : requestedLimit;
        final Notifications.Builder reply = Notifications.newBuilder();
        for (final NotificationEvent event : recent(subject, roles, metadata.activeAppId(), limit)) {
            reply.addNotifications(toProto(event));
        }
        return reply.build();
    }

    /**
     * Sink for the plugin host's rate-capped notifications (plugin intake): maps the host's source-stamped
     * notification to a domain event addressed to all entitled sessions of the active app, and raises it.
     * The event gets a fresh random id and the current time.
     *
     * @param raised the notification a source raised, as the plugin host's rate cap passed it on
     */
    public void raiseFromSource(final PluginNotifications.RaisedNotification raised) {
        final List<NotificationAction> actions = raised.actions().stream()
                .map(action -> new NotificationAction(action.type(), action.label(), action.target()))
                .toList();
        raise(new NotificationEvent(UUID.randomUUID().toString(), fromSpi(raised.severity()), raised.title(),
                raised.body(), raised.eventClass(), Audience.all(), actions,
                System.currentTimeMillis() * 1000L, metadata.activeAppId()));
    }

    /**
     * UI-server sink for a notification arriving over the bus from a remote adapter (issue #52): the
     * distributed counterpart of {@link #raiseFromSource}. Unlike that in-process path, the id + timestamp
     * were stamped by the ADAPTER (carried on the bus) and are preserved here — never re-stamped — so an
     * at-least-once redelivery keeps the same id and the client dedupes. (The monolith's own plugins stay
     * on the direct in-process path; this is the seam a UI-tier server wires to a transport subscription.)
     *
     * @param bus the notification as the adapter published it; an unknown severity name degrades to INFO
     */
    public void raiseFromBus(final BusNotification bus) {
        raise(toEvent(bus, metadata.activeAppId()));
    }

    /** Maps a bus notification to a domain event addressed to all entitled sessions of {@code appId}. */
    static NotificationEvent toEvent(final BusNotification bus, final String appId) {
        final List<NotificationAction> actions = bus.actions().stream()
                .map(action -> new NotificationAction(action.type(), action.label(), action.target()))
                .toList();
        return new NotificationEvent(bus.id(), fromName(bus.severity()), bus.title(), bus.body(),
                bus.eventClass(), Audience.all(), actions, bus.tsMicros(), appId);
    }

    /** Parse a bus severity name to the domain {@link Severity}; an unknown name degrades to INFO. */
    private static Severity fromName(final String name) {
        try {
            return Severity.valueOf(name);
        } catch (final IllegalArgumentException unknown) {
            return Severity.INFO;
        }
    }

    /** A plugin's severity as the domain's: the two enums name the same five levels. */
    static Severity fromSpi(final NotificationSeverity severity) {
        return switch (severity) {
            case INFO -> Severity.INFO;
            case SUCCESS -> Severity.SUCCESS;
            case WARNING -> Severity.WARNING;
            case ERROR -> Severity.ERROR;
            case CRITICAL -> Severity.CRITICAL;
        };
    }

    private Collection<SessionView> liveViews() {
        final String appId = metadata.activeAppId();
        return sessions.liveSessions().stream()
                .map(session -> (SessionView) new ResumableSessionView(session, appId))
                .toList();
    }

    /** Adapts a {@link ResumableSession} to {@link SessionView}, encoding events to NOTIFICATION frames. */
    private static final class ResumableSessionView implements SessionView {
        private final ResumableSession session;
        private final String appId;

        ResumableSessionView(final ResumableSession backingSession, final String application) {
            this.session = backingSession;
            this.appId = application;
        }

        @Override
        public String sessionId() {
            return session.sessionId();
        }

        @Override
        public String subject() {
            return session.subject();
        }

        @Override
        public Set<String> roles() {
            return session.roles();
        }

        @Override
        public String appId() {
            return appId;
        }

        @Override
        public boolean active() {
            return session.attached();
        }

        @Override
        public void deliver(final NotificationEvent event) {
            session.send(0, MsgType.MSG_TYPE_NOTIFICATION, toProto(event));
        }

        @Override
        public void notifyGap(final long droppedCount) {
            // The compatibility gate (doc 08 §Notification recovery): an older client's codec rejects an
            // unknown MsgType, so the unsolicited push goes only to sessions that negotiated >= 1.15.
            // Fast-path check here; the send itself re-checks ATOMICALLY with rebind (a gap task that
            // passes this gate then stalls must not write to a since-downgraded binding's socket).
            if (!gapCapable(session.clientProtocolMinor())) {
                return;
            }
            session.sendIfMinorAtLeast(NOTIFICATION_RECOVERY_MIN_MINOR, 0,
                    MsgType.MSG_TYPE_NOTIFICATION_GAP,
                    NotificationGap.newBuilder().setDropped(droppedCount).build());
        }
    }

    /** Whether a session that negotiated {@code minor} may receive the unsolicited NOTIFICATION_GAP. */
    static boolean gapCapable(final int minor) {
        return minor >= NOTIFICATION_RECOVERY_MIN_MINOR;
    }

    private static Notification toProto(final NotificationEvent event) {
        final Notification.Builder builder = Notification.newBuilder()
                .setId(nz(event.id()))
                .setSeverity(toProtoSeverity(event.severity()))
                .setTitle(nz(event.title()))
                .setBody(nz(event.body()))
                .setEventClass(nz(event.eventClass()))
                .setTsMicros(event.tsMicros());
        for (final NotificationAction action : event.actions()) {
            builder.addActions(com.soliscode.webui.protocol.generated.v1.NotificationAction.newBuilder()
                    .setType(nz(action.type()))
                    .setLabel(nz(action.label()))
                    .setTarget(nz(action.target()))
                    .build());
        }
        return builder.build();
    }

    /** A domain severity as the wire's. */
    static com.soliscode.webui.protocol.generated.v1.Severity toProtoSeverity(final Severity severity) {
        return switch (severity) {
            case INFO -> com.soliscode.webui.protocol.generated.v1.Severity.SEVERITY_INFO;
            case SUCCESS -> com.soliscode.webui.protocol.generated.v1.Severity.SEVERITY_SUCCESS;
            case WARNING -> com.soliscode.webui.protocol.generated.v1.Severity.SEVERITY_WARNING;
            case ERROR -> com.soliscode.webui.protocol.generated.v1.Severity.SEVERITY_ERROR;
            case CRITICAL -> com.soliscode.webui.protocol.generated.v1.Severity.SEVERITY_CRITICAL;
        };
    }

    private static String nz(final String value) {
        return value == null ? "" : value;
    }
}
