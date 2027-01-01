/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;

/**
 * The Command Router (command-router.md): validates COMMAND submissions against the compiled
 * {@link CommandCatalog}, enforces admission + RBAC, routes to the owning adapter group over the
 * {@link CommandClient}, and owns the ACK→RESULT/REJECT/TIMEOUT lifecycle with per-session idempotency
 * and audit. Exactly one terminal event is emitted per command.
 *
 * <p>Each command's state transitions run inside a per-command {@code synchronized} reducer that only
 * mutates state and <em>decides</em> an {@link Action}; the side effects (emit to the session, audit, arm
 * or cancel the deadline) run <em>after</em> the lock is released, so a downstream callback can never
 * deadlock or re-enter the reducer. Audit and the transport hand-off run concurrently; ACK is emitted
 * once both complete; the deadline is armed only AFTER the ACK has been externally emitted (so a timeout
 * can never precede the ACK, #95); a reply arriving before the ACK is externally emitted is buffered and
 * drained right after it (ACK-before-terminal in every interleaving); reply-versus-timeout is one atomic
 * terminal claim.
 */
public final class CommandRouter implements AutoCloseable {

    static final String UNKNOWN_COMMAND = "UNKNOWN_COMMAND";
    static final String RATE_LIMITED = "RATE_LIMITED";
    static final String FORBIDDEN = "FORBIDDEN";
    static final String VALIDATION = "VALIDATION";
    static final String ROUTING_UNAVAILABLE = "ROUTING_UNAVAILABLE";
    // Outcome recorded when a command is terminated because its submission audit could not be written at
    // all. Distinct from TIMEOUT (which it reuses on the wire) so the audit trail can tell "we lost the
    // record" from "the adapter did not answer" — the client renders both as an unknown outcome.
    static final String OUTCOME_AUDIT_DROPPED = "AUDIT_DROPPED";
    static final String PROTOCOL_VIOLATION = "PROTOCOL_VIOLATION";

    private static final System.Logger LOG = System.getLogger(CommandRouter.class.getName());

    private volatile CommandCatalog catalog;
    private final CommandClient client;
    private final CommandAdmission admission;
    private final CommandAudit audit;
    private final DeadlineScheduler scheduler;
    private final int maxInFlightPerSession;
    private final Executor auditExecutor;
    private final @Nullable ExecutorService ownedAuditExecutor;

    private final Map<String, CommandState> byCorrelation = new ConcurrentHashMap<>();
    private final Map<UUID, CommandState> byRoute = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> inFlightBySession = new ConcurrentHashMap<>();
    private final AutoCloseable replyRegistration;

    /**
     * A router with a limit of 256 in-flight commands per session, auditing on its own virtual-thread
     * executor (shut down by {@link #close}).
     *
     * @param initialCatalog the catalog to route against until the first {@link #activate}
     * @param commandClient the transport to the adapter groups; the router registers for its replies here,
     *     and {@link #close} unregisters
     * @param commandAdmission the per-session admission gate
     * @param commandAudit the audit sink, whose submission disposition gates the ACK
     * @param deadlineScheduler the timer for command deadlines and idempotency-cache eviction
     * @throws NullPointerException if any argument is null
     */
    public CommandRouter(final CommandCatalog initialCatalog, final CommandClient commandClient,
            final CommandAdmission commandAdmission, final CommandAudit commandAudit,
            final DeadlineScheduler deadlineScheduler) {
        this(initialCatalog, commandClient, commandAdmission, commandAudit, deadlineScheduler, 256);
    }

    /**
     * A router with the given per-session in-flight limit, auditing on its own virtual-thread executor
     * (shut down by {@link #close}).
     *
     * @param initialCatalog the catalog to route against until the first {@link #activate}
     * @param commandClient the transport to the adapter groups; the router registers for its replies here,
     *     and {@link #close} unregisters
     * @param commandAdmission the per-session admission gate
     * @param commandAudit the audit sink, whose submission disposition gates the ACK
     * @param deadlineScheduler the timer for command deadlines and idempotency-cache eviction
     * @param inFlightLimit the most commands one session may have in flight; a submission beyond it is
     *     rejected {@code RATE_LIMITED}
     * @throws NullPointerException if any argument is null
     */
    public CommandRouter(final CommandCatalog initialCatalog, final CommandClient commandClient,
            final CommandAdmission commandAdmission, final CommandAudit commandAudit,
            final DeadlineScheduler deadlineScheduler, final int inFlightLimit) {
        this(initialCatalog, commandClient, commandAdmission, commandAudit, deadlineScheduler, inFlightLimit,
                Executors.newVirtualThreadPerTaskExecutor(), true);
    }

    /**
     * Test/embedding seam: inject the audit executor (e.g. a direct executor for deterministic tests).
     *
     * @param initialCatalog the catalog to route against until the first {@link #activate}
     * @param commandClient the transport to the adapter groups; the router registers for its replies here,
     *     and {@link #close} unregisters
     * @param commandAdmission the per-session admission gate
     * @param commandAudit the audit sink, whose submission disposition gates the ACK
     * @param deadlineScheduler the timer for command deadlines and idempotency-cache eviction
     * @param inFlightLimit the most commands one session may have in flight; a submission beyond it is
     *     rejected {@code RATE_LIMITED}
     * @param executor runs each routed command's submission audit; the caller owns it, so {@link #close}
     *     does not shut it down
     * @throws NullPointerException if any argument is null
     */
    public CommandRouter(final CommandCatalog initialCatalog, final CommandClient commandClient,
            final CommandAdmission commandAdmission, final CommandAudit commandAudit,
            final DeadlineScheduler deadlineScheduler, final int inFlightLimit, final Executor executor) {
        this(initialCatalog, commandClient, commandAdmission, commandAudit, deadlineScheduler, inFlightLimit,
                executor, false);
    }

    private CommandRouter(final CommandCatalog initialCatalog, final CommandClient commandClient,
            final CommandAdmission commandAdmission, final CommandAudit commandAudit,
            final DeadlineScheduler deadlineScheduler, final int inFlightLimit, final Executor executor,
            final boolean ownExecutor) {
        this.catalog = Objects.requireNonNull(initialCatalog, "initialCatalog");
        this.client = Objects.requireNonNull(commandClient, "client");
        this.admission = Objects.requireNonNull(commandAdmission, "admission");
        this.audit = Objects.requireNonNull(commandAudit, "audit");
        this.scheduler = Objects.requireNonNull(deadlineScheduler, "scheduler");
        this.maxInFlightPerSession = inFlightLimit;
        this.auditExecutor = Objects.requireNonNull(executor, "auditExecutor");
        this.ownedAuditExecutor = ownExecutor ? (ExecutorService) executor : null;
        this.replyRegistration = commandClient.onReply(this::onReply);
    }

    /**
     * The catalog currently in force — the same snapshot {@link #submit} would route against.
     *
     * @return the active catalog
     */
    public CommandCatalog catalog() {
        return catalog;
    }

    /**
     * Atomically replace the catalog on metadata activation (in-flight commands keep their compiled form).
     *
     * @param newCatalog the catalog later submissions are routed against
     * @throws NullPointerException if {@code newCatalog} is null
     */
    public void activate(final CommandCatalog newCatalog) {
        catalog = Objects.requireNonNull(newCatalog, "newCatalog");
    }

    /**
     * Submit a command for the full lifecycle (command-router.md). Its events, including a rejection, are
     * delivered to {@code ctx}'s outbound, not returned; a duplicate of a command still in flight emits
     * nothing. An exception from the audit or the outbound on a rejection or duplicate propagates.
     *
     * @param ctx the submitting session's context
     * @param frame the decoded submission
     */
    public void submit(final CommandContext ctx, final CommandFrame frame) {
        final CompiledCommand command = catalog.find(frame.commandId()).orElse(null);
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
        final Validation checked = validate(command, frame);
        if (!checked.errors().isEmpty()) {
            // A shape or budget reject audits the frame as received; a validator reject, the stripped one
            // (ADR-0055 D2).
            rejectImmediate(ctx, checked.frame(), command, VALIDATION, "invalid parameters", checked.errors());
            return;
        }
        route(ctx, checked.frame(), command);
    }

    private void route(final CommandContext ctx, final CommandFrame frame, final CompiledCommand command) {
        final String key = keyOf(ctx.sessionId(), frame.correlation());
        final int fingerprint = fingerprint(frame);
        final UUID routeId = UUID.randomUUID();
        final CommandState fresh = new CommandState(ctx, frame.correlation(), routeId, fingerprint,
                command.timeoutMs());
        final CommandState existing = byCorrelation.putIfAbsent(key, fresh);
        if (existing != null) {
            handleDuplicate(ctx, frame, command, existing, fingerprint);
            return;
        }
        final AtomicInteger inFlight = inFlightBySession.computeIfAbsent(ctx.sessionId(), s -> new AtomicInteger());
        if (inFlight.incrementAndGet() > maxInFlightPerSession) {
            inFlight.decrementAndGet();
            byCorrelation.remove(key, fresh);
            rejectImmediate(ctx, frame, command, RATE_LIMITED, "too many in-flight commands", List.of());
            return;
        }
        byRoute.put(routeId, fresh);

        final CommandAudit.Submission submission = new CommandAudit.Submission(ctx.sessionId(), ctx.sourceIp(),
                ctx.userId(), ctx.appId(), frame.commandId(), routeId,
                redact(frame.params(), command.sensitiveParamIds()), frame.groupId());
        auditExecutor.execute(() -> {       // audit concurrently with the hand-off; ACK gates on both
            // The DISPOSITION matters, not just completion: a DROPPED submission audit must not ACK.
            CommandAudit.Disposition disposition;
            try {
                disposition = audit.captureSubmission(submission);
            } catch (final Throwable t) {
                // An audit implementation that throws instead of returning a disposition is, for our
                // purposes, a drop — fail closed rather than treating the throw as "audited". An Error too:
                // left to escape, it would skip onAuditDone, so the command would never ACK, never arm a
                // deadline, and hold its in-flight slot for good (#335).
                LOG.log(Level.ERROR, "command audit threw; treating as DROPPED", t);
                disposition = CommandAudit.Disposition.DROPPED;
            }
            runLogged(fresh, fresh.onAuditDone(disposition));
        });
        final CommandEnvelope envelope = new CommandEnvelope(frame.commandId(), command.sourceId(), routeId,
                frame.correlation(), ctx.sessionId(), frame.params(), ctx.traceContext(),
                Duration.ofMillis(command.timeoutMs()), command.refreshes().stream()
                        .map(r -> new CommandEnvelope.TableRef(r.sourceId(), r.tableId())).toList());
        CompletionStage<Void> handoff;
        try {
            handoff = client.send(command.adapterGroup(), envelope);
        } catch (final Throwable t) {
            // A send that throws instead of returning a failed stage (InProcTransport's executor, once shut
            // down, rejects synchronously) is a failed hand-off, not a command left holding its slot (#335).
            LOG.log(t instanceof Error ? Level.ERROR : Level.WARNING, "command hand-off threw; treating as failed",
                    t);
            handoff = CompletableFuture.failedFuture(t);
        }
        handoff.whenComplete((ignored, error) ->
                runLogged(fresh, error != null ? fresh.onHandoffFailed() : fresh.onHandoffDone()));
    }

    private void handleDuplicate(final CommandContext ctx, final CommandFrame frame, final CompiledCommand command,
            final CommandState existing, final int fingerprint) {
        final UUID auditRoute = UUID.randomUUID();
        audit.captureSubmission(new CommandAudit.Submission(ctx.sessionId(), ctx.sourceIp(), ctx.userId(),
                ctx.appId(), frame.commandId(), auditRoute, redact(frame.params(), command.sensitiveParamIds()),
                frame.groupId()));
        if (existing.fingerprintDiffers(fingerprint)) {
            audit.recordOutcome(new CommandAudit.Outcome(auditRoute, "REJECT:" + PROTOCOL_VIOLATION));
            ctx.outbound().emit(new CommandEvent.Reject(frame.correlation(), PROTOCOL_VIOLATION,
                    "correlation reused with a different command or parameters", List.of()));
            return;
        }
        final CommandEvent cached = existing.cachedTerminal();   // duplicate: re-send cached terminal, else drop
        if (cached != null) {
            audit.recordOutcome(new CommandAudit.Outcome(auditRoute, "DUPLICATE_RESENT"));
            ctx.outbound().emit(cached);
        } else {
            audit.recordOutcome(new CommandAudit.Outcome(auditRoute, "DUPLICATE_IN_FLIGHT"));
        }
    }

    private void onReply(final CommandReply reply) {
        final CommandState state = byRoute.get(reply.routeId());
        if (state != null) {
            run(state, state.onReply(reply));
        }
        // else: a reply for an unknown/expired route (restart race) — dropped
    }

    private void rejectImmediate(final CommandContext ctx, final CommandFrame frame,
            final @Nullable CompiledCommand command,
            final String code, final String message, final List<CommandEvent.FieldError> errors) {
        final UUID routeId = UUID.randomUUID();
        final FieldMap redacted = command == null ? FieldMap.empty()
                : redact(frame.params(), command.sensitiveParamIds());
        audit.captureSubmission(new CommandAudit.Submission(ctx.sessionId(), ctx.sourceIp(), ctx.userId(),
                ctx.appId(), frame.commandId(), routeId, redacted, frame.groupId()));
        audit.recordOutcome(new CommandAudit.Outcome(routeId, "REJECT:" + code));
        ctx.outbound().emit(new CommandEvent.Reject(frame.correlation(), code, message, errors));
    }

    /**
     * Execute the side effects decided by a reducer transition, outside the per-command lock.
     *
     * <p>The transition is already decided, so its bookkeeping ({@link #settle}) runs even when a side
     * effect throws, an Error included: otherwise a terminal never frees its in-flight slot or correlation
     * entry, and an ACK never arms the deadline that would (#335). The first throw propagates, with any
     * later one suppressed into it.
     */
    private void run(final CommandState state, final @Nullable Action action) {
        if (action == null) {
            return;
        }
        try {
            sideEffects(state, action);
        } catch (final Throwable t) {
            try {
                settle(state, action);
            } catch (final Throwable later) {
                t.addSuppressed(later);
            }
            throw t;
        }
        settle(state, action);
    }

    /**
     * {@link #run} on a thread where no caller reads a throw: the hand-off's {@code whenComplete} (whose
     * stage nobody reads) and the audit executor. The throw is logged with its trace rather than lost (#335).
     */
    private void runLogged(final CommandState state, final @Nullable Action action) {
        try {
            run(state, action);
        } catch (final Throwable t) {
            LOG.log(t instanceof Error ? Level.ERROR : Level.WARNING, "command transition threw; contained", t);
        }
    }

    /** Cancel, emit, then audit the outcome: the audit runs even when an emit throws, so it is never lost. */
    private void sideEffects(final CommandState state, final Action action) {
        final var deadline = action.cancelDeadline();
        if (deadline != null) {
            deadline.cancel();   // best-effort
        }
        try {
            for (final CommandEvent event : action.events()) {
                state.ctx.outbound().emit(event);   // emits happen outside the per-command lock
            }
        } catch (final Throwable t) {
            try {
                recordOutcome(state, action);
            } catch (final Throwable later) {
                t.addSuppressed(later);
            }
            throw t;
        }
        recordOutcome(state, action);
    }

    private void recordOutcome(final CommandState state, final Action action) {
        if (action.outcome() != null) {
            audit.recordOutcome(new CommandAudit.Outcome(state.routeId, action.outcome()));
        }
    }

    private void settle(final CommandState state, final Action action) {
        if (action.releaseInFlight()) {
            releaseAndEvict(state);
        }
        if (action.drainAfterAck()) {
            // The ACK has now been EXTERNALLY emitted (above), or its emit threw: either way the attempt is
            // over (#335; the client accepts a terminal without an ACK). Mark it observed and drain a reply that
            // raced that emit, so ACK precedes the terminal in EVERY interleaving (#95). If no reply raced in, the
            // command is live — arm the deadline NOW, AFTER the ACK, so a timeout can never precede it. A
            // reply landing between the drain and arming terminates directly; setDeadline cancels the timer
            // immediately when the state is already terminal, so nothing leaks or double-fires.
            final Action drained = state.onAckEmitted();
            if (drained != null) {
                run(state, drained);
            } else {
                armDeadline(state);
            }
        }
    }

    private void armDeadline(final CommandState state) {
        state.setDeadline(scheduler.schedule(() -> run(state, state.onTimeout()),
                Duration.ofMillis(state.timeoutMs)));
    }

    private void releaseAndEvict(final CommandState state) {
        byRoute.remove(state.routeId);
        final AtomicInteger inFlight = inFlightBySession.get(state.ctx.sessionId());
        if (inFlight != null) {
            inFlight.decrementAndGet();
        }
        // keep the terminal cached for idempotent re-emit, then evict the correlation entry after the TTL
        scheduler.schedule(() -> byCorrelation.remove(keyOf(state.ctx.sessionId(), state.correlation), state),
                Duration.ofMillis(state.timeoutMs * 2));
    }

    /**
     * What param validation decided: the field errors (empty to route) and the frame every later step takes.
     *
     * @param errors the field errors; non-empty means reject
     * @param frame the frame as received (a shape or budget reject) or with hidden params stripped
     */
    private record Validation(List<CommandEvent.FieldError> errors, CommandFrame frame) { }

    /**
     * Param validation (ADR-0055 D2): the shape gate over every present declared param; the param rules, which
     * hide (and strip) params and may require others; then each visible param's validator with its effective
     * requiredness. After the strip, the stripped frame is the only frame.
     */
    private static Validation validate(final CompiledCommand command, final CommandFrame frame) {
        final List<CommandEvent.FieldError> shape = new ArrayList<>();
        for (final ParamValidator validator : command.params()) {
            final Object value = frame.params().get(validator.id());
            if (value != null) {
                validator.carrierError(value)
                        .ifPresent(message -> shape.add(new CommandEvent.FieldError(validator.id(), message)));
            }
        }
        if (!shape.isEmpty()) {
            return new Validation(shape, frame);
        }
        final ParamRuleSet.Outcome ruled = command.rules().apply(frame.params());
        if (!ruled.errors().isEmpty()) {
            return new Validation(ruled.errors(), frame);
        }
        final CommandFrame stripped = ruled.hidden().isEmpty() ? frame : new CommandFrame(frame.subId(),
                frame.correlation(), frame.commandId(), ruled.params(), frame.groupId());
        final List<CommandEvent.FieldError> errors = new ArrayList<>();
        for (final ParamValidator validator : command.params()) {
            if (ruled.hidden().contains(validator.id())) {
                continue; // never required, never refused: it is no longer in the frame
            }
            final boolean required = validator.required() || ruled.required().contains(validator.id());
            validator.validate(stripped.params().get(validator.id()), required)
                    .ifPresent(message -> errors.add(new CommandEvent.FieldError(validator.id(), message)));
        }
        return new Validation(errors, stripped);
    }

    private static FieldMap redact(final FieldMap params, final Set<String> sensitiveIds) {
        if (sensitiveIds.isEmpty()) {
            return params;
        }
        final FieldMap.Builder builder = FieldMap.builder();
        for (final String column : params.columns()) {
            if (!sensitiveIds.contains(column)) {
                builder.put(column, Objects.requireNonNull(params.get(column),
                        "a FieldMap holds no null value, and this is one of its own columns"));
            }
        }
        return builder.build();
    }

    private static int fingerprint(final CommandFrame frame) {
        int hash = frame.commandId().hashCode();
        for (final String column : frame.params().columns()) {
            hash = 31 * hash + column.hashCode();
            final Object value = frame.params().get(column);
            hash = 31 * hash + (value == null ? 0 : value.hashCode());
        }
        return hash;
    }

    private static String keyOf(final String sessionId, final long correlation) {
        return sessionId.length() + ":" + sessionId + ":" + correlation;
    }

    @Override
    public void close() {
        if (ownedAuditExecutor != null) {
            ownedAuditExecutor.shutdownNow();
        }
        try {
            replyRegistration.close();
        } catch (final Exception ignored) {
            // best-effort
        }
    }

    /**
     * A decided transition's side effects, run outside the per-command lock by {@link #run}.
     * {@code drainAfterAck} marks the ACK-only action: after its ACK emits, {@code run} calls
     * {@link CommandState#onAckEmitted} to drain a reply that raced the emit and otherwise arm the deadline
     * — so the ACK is always externally emitted before any terminal or timeout (#95).
     */
    private record Action(List<CommandEvent> events, @Nullable String outcome,
            DeadlineScheduler.@Nullable Cancellable cancelDeadline, boolean releaseInFlight, boolean drainAfterAck) {
    }

    /**
     * Per-command lifecycle state. Every transition runs under {@code synchronized(this)} and only mutates
     * state + returns an {@link Action}; {@link CommandRouter#run} performs the side effects after the lock
     * is released.
     */
    private static final class CommandState {

        private final CommandContext ctx;
        private final long correlation;
        private final UUID routeId;
        private final int fingerprint;
        private final long timeoutMs;

        private boolean auditDone;
        private CommandAudit.@Nullable Disposition auditDisposition;
        private boolean handoffDone;
        private boolean acked;
        // Set by run() AFTER the ACK is externally emitted, or its emit threw (an emission-observed gate, NOT
        // the ACK-decision gate `acked`): a reply arriving before this is buffered, not terminated
        // independently (#95).
        private boolean ackEmitted;
        private boolean terminal;
        private @Nullable CommandReply bufferedReply;
        private @Nullable CommandEvent cachedTerminalEvent;
        private DeadlineScheduler.@Nullable Cancellable deadline;

        private CommandState(final CommandContext context, final long correlationId, final UUID route,
                final int paramsFingerprint, final long timeout) {
            this.ctx = context;
            this.correlation = correlationId;
            this.routeId = route;
            this.fingerprint = paramsFingerprint;
            this.timeoutMs = timeout;
        }

        synchronized @Nullable Action onAuditDone(final CommandAudit.Disposition disposition) {
            auditDone = true;
            auditDisposition = disposition;
            return maybeAck();
        }

        synchronized @Nullable Action onHandoffDone() {
            handoffDone = true;
            return maybeAck();
        }

        synchronized @Nullable Action onHandoffFailed() {
            if (terminal) {
                return null;
            }
            return terminate(new CommandEvent.Reject(correlation, ROUTING_UNAVAILABLE,
                    "command could not be routed", List.of()), "REJECT:" + ROUTING_UNAVAILABLE);
        }

        private @Nullable Action maybeAck() {
            if (acked || terminal || !auditDone || !handoffDone) {
                return null;
            }
            // Fail closed on the ACK when the submission audit was DROPPED (both the sync and the async
            // write failed). The command was handed off concurrently with the audit, so it may well have
            // executed — claiming failure would be a lie, but ACKing it would report success for an action
            // with NO durable record, which is exactly the compliance hole the disposition bridge exists to
            // close. "Unknown outcome" is the honest state, and the client already renders the command's
            // `unknownOutcomeGuidance` for a Timeout event. The server-side outcome is tagged AUDIT_DROPPED
            // so the audit trail (and the audit.dropped CRITICAL alert) can tell this from a real timeout.
            // DEGRADED still ACKs: the async write succeeded, so the event is queued and the loss is
            // bounded + counted. A handoff FAILURE has already terminated as ROUTING_UNAVAILABLE above.
            if (auditDisposition == CommandAudit.Disposition.DROPPED) {
                bufferedReply = null;   // a reply that beat the gate is moot — we are terminating unknown
                return terminate(new CommandEvent.Timeout(correlation, timeoutMs), OUTCOME_AUDIT_DROPPED);
            }
            acked = true;
            final CommandEvent ack = new CommandEvent.Ack(correlation, System.currentTimeMillis() * 1_000);
            if (bufferedReply != null) {                 // a reply arrived before the ACK decision — bundle
                final CommandReply reply = bufferedReply;    // [Ack, terminal] into one action (already ordered)
                bufferedReply = null;
                terminal = true;
                cachedTerminalEvent = toEvent(reply);
                return new Action(List.of(ack, cachedTerminalEvent),
                        reply instanceof CommandReply.Reject r ? "REJECT:" + r.code() : "RESULT", deadline,
                        true, false);
            }
            // ACK now, but a reply may still race its emit — mark this the drain-after-ACK action: run()
            // emits the ACK, THEN drains any raced reply / arms the deadline (#95). No deadline is armed here.
            return new Action(List.of(ack), null, null, false, true);
        }

        /**
         * Called by {@link CommandRouter#run} AFTER the ACK-only action's ACK has been externally emitted.
         * Records the emission and drains a reply that raced the emit into a terminal (so ACK precedes it);
         * returns null when no reply raced in (run then arms the deadline) — #95.
         */
        synchronized @Nullable Action onAckEmitted() {
            ackEmitted = true;
            if (bufferedReply != null) {
                final CommandReply reply = bufferedReply;
                bufferedReply = null;
                return terminate(toEvent(reply),
                        reply instanceof CommandReply.Reject r ? "REJECT:" + r.code() : "RESULT");
            }
            return null;
        }

        synchronized @Nullable Action onReply(final CommandReply reply) {
            if (terminal) {
                return null;                  // late reply after a terminal — dropped
            }
            if (!acked || !ackEmitted) {
                // Buffer until the ACK is externally EMITTED (not merely decided): a reply landing in the
                // acked-but-not-yet-emitted window must not terminate + emit independently, or it could beat
                // the ACK onto the wire (#95). First reply wins — a later one is dropped, not overwritten.
                if (bufferedReply == null) {
                    bufferedReply = reply;
                }
                return null;
            }
            return terminate(toEvent(reply),
                    reply instanceof CommandReply.Reject r ? "REJECT:" + r.code() : "RESULT");
        }

        synchronized @Nullable Action onTimeout() {
            if (terminal) {
                return null;   // the deadline is armed at ACK, so a timeout can only race a reply, never precede ACK
            }
            return terminate(new CommandEvent.Timeout(correlation, timeoutMs), "TIMEOUT");
        }

        private Action terminate(final CommandEvent event, final String outcome) {
            terminal = true;
            cachedTerminalEvent = event;
            return new Action(List.of(event), outcome, deadline, true, false);
        }

        synchronized void setDeadline(final DeadlineScheduler.Cancellable cancellable) {
            if (terminal) {
                cancellable.cancel();         // already terminal: the just-armed timer is redundant
            } else {
                deadline = cancellable;
            }
        }

        synchronized @Nullable CommandEvent cachedTerminal() {
            return cachedTerminalEvent;
        }

        synchronized boolean fingerprintDiffers(final int other) {
            return fingerprint != other;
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
