package com.soliscode.webui.monolith;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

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
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Notification;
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

    private final SessionManager sessions;
    private final MetadataService metadata;
    private final ExecutorService deliveryExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final NotificationService service;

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
    }

    @PreDestroy
    void shutdown() {
        deliveryExecutor.shutdownNow();
    }

    /** Raise a server-originated notification; resolves the audience and delivers it (ordered per session). */
    public void raise(final NotificationEvent event) {
        service.raise(event);
    }

    /** The caller's recent notification history (panel backfill + gap healing, #51) — newest first. */
    public List<NotificationEvent> recent(final String userId, final Set<String> roles, final String appId,
            final int limit) {
        return service.recent(userId, roles, appId, limit);
    }

    /**
     * Sink for the plugin host's rate-capped notifications (plugin intake): maps the host's source-stamped
     * notification to a domain event addressed to all entitled sessions of the active app, and raises it.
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

    private static Severity fromSpi(final NotificationSeverity severity) {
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
            builder.addActions(com.soliscode.webui.protocol.v1.NotificationAction.newBuilder()
                    .setType(nz(action.type()))
                    .setLabel(nz(action.label()))
                    .setTarget(nz(action.target()))
                    .build());
        }
        return builder.build();
    }

    private static com.soliscode.webui.protocol.v1.Severity toProtoSeverity(final Severity severity) {
        return switch (severity) {
            case INFO -> com.soliscode.webui.protocol.v1.Severity.SEVERITY_INFO;
            case SUCCESS -> com.soliscode.webui.protocol.v1.Severity.SEVERITY_SUCCESS;
            case WARNING -> com.soliscode.webui.protocol.v1.Severity.SEVERITY_WARNING;
            case ERROR -> com.soliscode.webui.protocol.v1.Severity.SEVERITY_ERROR;
            case CRITICAL -> com.soliscode.webui.protocol.v1.Severity.SEVERITY_CRITICAL;
        };
    }

    private static String nz(final String value) {
        return value == null ? "" : value;
    }
}
