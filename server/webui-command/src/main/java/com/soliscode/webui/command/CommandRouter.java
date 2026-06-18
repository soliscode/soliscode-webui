package com.soliscode.webui.command;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;

/**
 * The Command Router (command-router.md): validates COMMAND submissions against the compiled
 * {@link CommandCatalog}, enforces admission + RBAC, routes to the owning adapter group over the
 * {@link CommandClient}, and owns the ACK→RESULT/REJECT/TIMEOUT lifecycle with per-session idempotency
 * and audit. Exactly one terminal event is emitted per command; the reply-vs-timeout race is linearized
 * by a per-command synchronized reducer (see {@link CommandState}).
 *
 * <p>Validation/admission/RBAC failures reject immediately with no ACK; a transport hand-off failure
 * rejects {@code ROUTING_UNAVAILABLE} (no ACK); ACK is emitted only once both the synchronous audit and
 * the transport hand-off complete, after which a reply or the deadline produces the single terminal.
 */
public final class CommandRouter implements AutoCloseable {

    static final String UNKNOWN_COMMAND = "UNKNOWN_COMMAND";
    static final String RATE_LIMITED = "RATE_LIMITED";
    static final String FORBIDDEN = "FORBIDDEN";
    static final String VALIDATION = "VALIDATION";
    static final String ROUTING_UNAVAILABLE = "ROUTING_UNAVAILABLE";
    static final String PROTOCOL_VIOLATION = "PROTOCOL_VIOLATION";


    private final AtomicReference<CommandCatalog> catalog;
    private final CommandClient client;
    private final CommandAdmission admission;
    private final CommandAudit audit;
    private final DeadlineScheduler scheduler;
    private final int maxInFlightPerSession;

    private final Map<String, CommandState> byCorrelation = new ConcurrentHashMap<>();
    private final Map<UUID, CommandState> byRoute = new ConcurrentHashMap<>();
    private final AutoCloseable replyRegistration;

    public CommandRouter(final CommandCatalog initialCatalog, final CommandClient commandClient,
            final CommandAdmission commandAdmission, final CommandAudit commandAudit,
            final DeadlineScheduler deadlineScheduler) {
        this(initialCatalog, commandClient, commandAdmission, commandAudit, deadlineScheduler, 256);
    }

    public CommandRouter(final CommandCatalog initialCatalog, final CommandClient commandClient,
            final CommandAdmission commandAdmission, final CommandAudit commandAudit,
            final DeadlineScheduler deadlineScheduler, final int inFlightLimit) {
        this.catalog = new AtomicReference<>(Objects.requireNonNull(initialCatalog, "initialCatalog"));
        this.client = Objects.requireNonNull(commandClient, "client");
        this.admission = Objects.requireNonNull(commandAdmission, "admission");
        this.audit = Objects.requireNonNull(commandAudit, "audit");
        this.scheduler = Objects.requireNonNull(deadlineScheduler, "scheduler");
        this.maxInFlightPerSession = inFlightLimit;
        this.replyRegistration = client.onReply(this::onReply);
    }

    /** Atomically replace the catalog on metadata activation (in-flight commands keep their compiled form). */
    public void activate(final CommandCatalog newCatalog) {
        catalog.set(Objects.requireNonNull(newCatalog, "newCatalog"));
    }

    /** Submit a command for the full lifecycle (command-router.md). */
    public void submit(final CommandContext ctx, final CommandFrame frame) {
        final CompiledCommand command = catalog.get().find(frame.commandId()).orElse(null);
        if (command == null) {
            rejectImmediate(ctx, frame, null, UNKNOWN_COMMAND, "no such command", List.of());
            return;
        }
        if (!admission.tryAdmit(ctx.sessionId())) {
            rejectImmediate(ctx, frame, command, RATE_LIMITED, "command rate limit exceeded", List.of());
            return;
        }
        if (!command.requiredRoles().isEmpty() && Collections.disjoint(ctx.roles(), command.requiredRoles())) {
            rejectImmediate(ctx, frame, command, FORBIDDEN, "not permitted", List.of());
            return;
        }
        final List<CommandEvent.FieldError> errors = validate(command, frame.params());
        if (!errors.isEmpty()) {
            rejectImmediate(ctx, frame, command, VALIDATION, "invalid parameters", errors);
            return;
        }
        route(ctx, frame, command);
    }

    private void route(final CommandContext ctx, final CommandFrame frame, final CompiledCommand command) {
        final String key = keyOf(ctx.sessionId(), frame.correlation());
        final UUID routeId = UUID.randomUUID();
        final CommandState fresh = new CommandState(ctx, frame.correlation(), routeId, frame.commandId(),
                command.timeoutMs());
        final CommandState existing = byCorrelation.putIfAbsent(key, fresh);
        if (existing != null) {
            if (!existing.commandId.equals(frame.commandId())) {
                emit(ctx.outbound(), new CommandEvent.Reject(frame.correlation(), PROTOCOL_VIOLATION,
                        "correlation reused with a different command", List.of()));
            } else {
                existing.reEmit(ctx.outbound());   // duplicate: re-send the cached terminal, or drop if in flight
            }
            return;
        }
        if (countForSession(ctx.sessionId()) > maxInFlightPerSession) {
            byCorrelation.remove(key, fresh);
            rejectImmediate(ctx, frame, command, RATE_LIMITED, "too many in-flight commands", List.of());
            return;
        }
        byRoute.put(routeId, fresh);
        fresh.onEvictAfter(key, command.timeoutMs() * 2);

        // synchronous audit (gates ACK), then async transport hand-off; ACK fires when both complete
        audit.captureSubmission(new CommandAudit.Submission(ctx.sessionId(), ctx.userId(), ctx.appId(),
                frame.commandId(), routeId, redact(frame.params(), command.sensitiveParamIds())));
        fresh.onAuditDone();
        final CommandEnvelope envelope = new CommandEnvelope(frame.commandId(), command.sourceId(), routeId,
                frame.correlation(), ctx.sessionId(), frame.params(), ctx.traceContext(),
                Duration.ofMillis(command.timeoutMs()));
        client.send(command.adapterGroup(), envelope).whenComplete((ignored, error) -> {
            if (error != null) {
                fresh.onHandoffFailed();
            } else {
                fresh.onHandoffDone();
            }
        });
    }

    private void onReply(final CommandReply reply) {
        final CommandState state = byRoute.get(reply.routeId());
        if (state != null) {
            state.onReply(reply);
        }
        // else: a reply for an unknown/expired route (restart race) — dropped (counted by metrics later)
    }

    private void rejectImmediate(final CommandContext ctx, final CommandFrame frame, final CompiledCommand command,
            final String code, final String message, final List<CommandEvent.FieldError> errors) {
        final UUID routeId = UUID.randomUUID();
        final FieldMap redacted = command == null ? FieldMap.empty()
                : redact(frame.params(), command.sensitiveParamIds());
        audit.captureSubmission(new CommandAudit.Submission(ctx.sessionId(), ctx.userId(), ctx.appId(),
                frame.commandId(), routeId, redacted));
        audit.recordOutcome(new CommandAudit.Outcome(routeId, "REJECT:" + code));
        emit(ctx.outbound(), new CommandEvent.Reject(frame.correlation(), code, message, errors));
    }

    private List<CommandEvent.FieldError> validate(final CompiledCommand command, final FieldMap params) {
        final List<CommandEvent.FieldError> errors = new ArrayList<>();
        for (final ParamValidator validator : command.params()) {
            validator.validate(params.get(validator.id()))
                    .ifPresent(message -> errors.add(new CommandEvent.FieldError(validator.id(), message)));
        }
        return errors;
    }

    private static FieldMap redact(final FieldMap params, final java.util.Set<String> sensitiveIds) {
        if (sensitiveIds.isEmpty()) {
            return params;
        }
        final FieldMap.Builder builder = FieldMap.builder();
        for (final String column : params.columns()) {
            if (!sensitiveIds.contains(column)) {
                builder.put(column, params.get(column));
            }
        }
        return builder.build();
    }

    private static String keyOf(final String sessionId, final long correlation) {
        return sessionId.length() + ":" + sessionId + ":" + correlation;
    }

    private int countForSession(final String sessionId) {
        final String prefix = sessionId.length() + ":" + sessionId + ":";
        int count = 0;
        for (final String key : byCorrelation.keySet()) {
            if (key.startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    private static void emit(final CommandOutbound outbound, final CommandEvent event) {
        outbound.emit(event);
    }

    @Override
    public void close() {
        try {
            replyRegistration.close();
        } catch (final Exception ignored) {
            // best-effort
        }
    }

    /** Per-command lifecycle state; all transitions run under {@code synchronized(this)} (one reducer). */
    private final class CommandState {

        private final CommandContext ctx;
        private final long correlation;
        private final UUID routeId;
        private final String commandId;
        private final long timeoutMs;

        private boolean auditDone;
        private boolean handoffDone;
        private boolean acked;
        private boolean terminal;
        private CommandReply bufferedReply;
        private CommandEvent cachedTerminal;
        private DeadlineScheduler.Cancellable deadline;
        private DeadlineScheduler.Cancellable eviction;

        private CommandState(final CommandContext context, final long correlationId, final UUID route,
                final String command, final long timeout) {
            this.ctx = context;
            this.correlation = correlationId;
            this.routeId = route;
            this.commandId = command;
            this.timeoutMs = timeout;
        }

        synchronized void onAuditDone() {
            auditDone = true;
            maybeAck();
        }

        synchronized void onHandoffDone() {
            handoffDone = true;
            maybeAck();
        }

        synchronized void onHandoffFailed() {
            if (terminal) {
                return;
            }
            terminate(new CommandEvent.Reject(correlation, ROUTING_UNAVAILABLE, "command could not be routed",
                    List.of()), "REJECT:" + ROUTING_UNAVAILABLE);   // no ACK — the user knows it never left
        }

        private void maybeAck() {
            if (acked || terminal || !auditDone || !handoffDone) {
                return;
            }
            acked = true;
            ctx.outbound().emit(new CommandEvent.Ack(correlation, scheduler.nowNanos() / 1_000));
            deadline = scheduler.schedule(this::onTimeout, Duration.ofMillis(timeoutMs));
            if (bufferedReply != null) {
                final CommandReply reply = bufferedReply;
                bufferedReply = null;
                applyReply(reply);
            }
        }

        synchronized void onReply(final CommandReply reply) {
            if (!acked) {
                bufferedReply = reply;   // hold until the ACK gate opens
                return;
            }
            applyReply(reply);
        }

        private void applyReply(final CommandReply reply) {
            if (terminal) {
                return;   // late reply after timeout — dropped
            }
            terminate(toEvent(reply), reply instanceof CommandReply.Reject r ? "REJECT:" + r.code() : "RESULT");
        }

        synchronized void onTimeout() {
            if (terminal) {
                return;
            }
            terminate(new CommandEvent.Timeout(correlation, timeoutMs), "TIMEOUT");
        }

        private void terminate(final CommandEvent event, final String outcome) {
            terminal = true;
            cachedTerminal = event;
            ctx.outbound().emit(event);
            audit.recordOutcome(new CommandAudit.Outcome(routeId, outcome));
            byRoute.remove(routeId);              // no more replies routed; keep byCorrelation for idempotent re-emit
            if (deadline != null) {
                deadline.cancel();                // best-effort
            }
        }

        synchronized void reEmit(final CommandOutbound outbound) {
            if (cachedTerminal != null) {
                outbound.emit(cachedTerminal);   // the client missed the terminal; re-send it
            }
            // else still in flight — drop; the original submission's outcome will arrive
        }

        synchronized void onEvictAfter(final String key, final long ttlMs) {
            eviction = scheduler.schedule(() -> {
                byCorrelation.remove(key, this);
                byRoute.remove(routeId);
            }, Duration.ofMillis(ttlMs));
        }

        private CommandEvent toEvent(final CommandReply reply) {
            return switch (reply) {
                case CommandReply.Result result -> new CommandEvent.Result(correlation, result.payload());
                case CommandReply.Reject reject -> new CommandEvent.Reject(correlation, reject.code(),
                        reject.message(), reject.fieldErrors().stream()
                                .map(e -> new CommandEvent.FieldError(e.field(), e.message())).toList());
            };
        }
    }
}
