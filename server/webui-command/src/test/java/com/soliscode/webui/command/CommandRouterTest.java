/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The command router lifecycle: validation/RBAC/admission rejects, ACK→RESULT/TIMEOUT, idempotency, race. */
class CommandRouterTest {

    private static final String APP_JSON = """
        { "metadataVersion": "1.0", "app": { "id": "market-app", "version": "1.0.0" },
          "dataSources": [{ "id": "src.oms", "plugin": "p", "adapterGroup": "oms-adapters" }],
          "commands": [{ "id": "cmd.submit-order", "source": "src.oms", "timeoutMs": 1000,
            "unknownOutcomeGuidance": "check", "requiredRoles": ["trader"],
            "params": [{ "id": "symbol", "type": "string", "required": true },
                       { "id": "qty", "type": "int64", "required": true, "minimum": 1 }] },
            { "id": "cmd.cancel-order", "source": "src.oms", "timeoutMs": 1000,
              "unknownOutcomeGuidance": "check", "requiredRoles": ["trader"], "params": [] }] }""";

    private final CommandCatalog catalog =
            CommandCatalog.compile(new AppDefinition("market-app", "1.0.0", "etag", APP_JSON));
    private final FakeClient client = new FakeClient();
    private final ManualScheduler scheduler = new ManualScheduler();
    private final RecordingOutbound outbound = new RecordingOutbound();

    private CommandRouter router(final CommandAdmission admission) {
        // direct audit executor → deterministic (synchronous) ACK gating in tests
        return new CommandRouter(catalog, client, admission, new RecordingAudit(), scheduler, 256, Runnable::run);
    }

    private CommandContext ctx(final Set<String> roles) {
        return new CommandContext("sess-1", "203.0.113.9", "trader-1", "market-app", roles, Map.of(), outbound);
    }

    private static CommandFrame validFrame() {
        return CommandFrame.ungrouped(1, 42L, "cmd.submit-order",
                FieldMap.builder().string("symbol", "AAPL").int64("qty", 5).build());
    }

    @Test
    void carriesTheBulkGroupIdIntoTheSubmissionAudit() {
        // #67 slice 4: a grouped COMMAND frame's group_id reaches the audit submission (the N rows of one
        // fan-out are then recorded as one action); an ungrouped frame audits with a blank group.
        final RecordingAudit audit = new RecordingAudit();
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), new CommandFrame(1, 7L, "cmd.submit-order",
                    FieldMap.builder().string("symbol", "AAPL").int64("qty", 5).build(), "grp-42"));
            assertEquals(List.of("grp-42"), audit.submissionGroupIds);

            router.submit(ctx(Set.of("trader")), validFrame()); // ungrouped ⇒ blank group id
            assertEquals("", audit.submissionGroupIds.get(1));
        }
    }

    @Test
    void carriesTheSocketSourceAddressIntoEverySubmissionAudit() {
        // ADR-0053 D5: the command.submit row names the socket the command arrived on. Each of the router's
        // three submission captures is reached: routed, duplicate (same correlation), and rejected.
        final RecordingAudit audit = new RecordingAudit();
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            router.submit(ctx(Set.of("trader")), validFrame());
            router.submit(ctx(Set.of()), new CommandFrame(1, 99L, "cmd.submit-order", FieldMap.empty(), ""));
            assertEquals(List.of("203.0.113.9", "203.0.113.9", "203.0.113.9"), audit.submissionSources);
        }
    }

    @Test
    void boundsAForgedOverLongGroupIdSoItCannotOverflowTheAudit() {
        // #67 slice 4: a forged, near-frame-sized group_id is capped at ingestion, so it can't overflow the
        // bounded audit-detail column and force an ACK-blocking audit drop for an otherwise valid command.
        final CommandFrame forged =
                new CommandFrame(1, 1L, "cmd.submit-order", FieldMap.empty(), "x".repeat(5000));
        assertEquals(64, forged.groupId().length());
        assertEquals("", CommandFrame.ungrouped(1, 1L, "cmd.submit-order", FieldMap.empty()).groupId());
    }

    @Test
    void happyPathAcksThenResults() {
        final CommandRouter router = router(CommandAdmission.ALLOW_ALL);
        router.submit(ctx(Set.of("trader")), validFrame());
        assertEquals(1, client.sent.size(), "the command was routed");
        assertInstanceOf(CommandEvent.Ack.class, outbound.events.get(0), "ACK after audit + hand-off");

        client.reply(new CommandReply.Result(client.lastRouteId(), FieldMap.builder().string("id", "O-1").build()));
        assertInstanceOf(CommandEvent.Result.class, outbound.events.get(1));
        assertEquals(2, outbound.events.size(), "exactly ACK + RESULT");
    }

    /**
     * #95: a reply that lands WHILE the ACK is being emitted (acked decided, ACK not yet externally emitted)
     * must not terminate + emit ahead of the ACK. Modelled with an outbound whose ACK emit delivers a reply
     * — re-entering the router — BEFORE recording, so a terminal emitted independently would record ahead of
     * the ACK. The wire must still read ACK then terminal; the reply is buffered and drained after the ACK.
     */
    @Test
    void aReplyRacingTheAckEmitDoesNotBeatTheAckOntoTheWire() {
        final java.util.concurrent.atomic.AtomicBoolean injected = new java.util.concurrent.atomic.AtomicBoolean();
        final RaceOutbound race = new RaceOutbound(event -> {
            if (event instanceof CommandEvent.Ack && injected.compareAndSet(false, true)) {
                client.reply(new CommandReply.Result(client.lastRouteId(),
                        FieldMap.builder().string("id", "O-1").build()));
            }
        });
        final CommandRouter router = router(CommandAdmission.ALLOW_ALL);
        router.submit(
                new CommandContext("sess-1", "203.0.113.9", "trader-1", "market-app", Set.of("trader"), Map.of(), race),
                validFrame());

        assertEquals(2, race.events.size(), "exactly ACK + terminal");
        assertInstanceOf(CommandEvent.Ack.class, race.events.get(0), "ACK emitted first, even under the race");
        assertInstanceOf(CommandEvent.Result.class, race.events.get(1), "then the terminal");
    }

    // ── #81: the ACK gates on the audit DISPOSITION, not merely on audit completion ──────────────

    /**
     * A DROPPED submission audit (both the sync and the async write failed) must NOT be ACKed: the
     * command was handed off concurrently so it may have executed, but reporting success for an action
     * with no durable record is the compliance hole. The honest terminal is "unknown outcome".
     */
    @Test
    void doesNotAckWhenTheSubmissionAuditWasDropped() {
        final RecordingAudit audit = new RecordingAudit(CommandAudit.Disposition.DROPPED, false);
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), validFrame());

            assertEquals(1, client.sent.size(), "the command was still handed off (audit runs concurrently)");
            assertTrue(outbound.events.stream().noneMatch(e -> e instanceof CommandEvent.Ack),
                    "a dropped audit must never ACK");
            assertEquals(1, outbound.events.size(), "exactly one terminal event");
            assertInstanceOf(CommandEvent.Timeout.class, outbound.events.get(0),
                    "terminates as an unknown outcome, which the client renders via unknownOutcomeGuidance");
            assertTrue(audit.outcomes.contains(CommandRouter.OUTCOME_AUDIT_DROPPED),
                    "the outcome is tagged AUDIT_DROPPED so it is distinguishable from a real timeout");
        }
    }

    /** A late reply after an audit-dropped termination is ignored — exactly one terminal event. */
    @Test
    void ignoresAReplyThatArrivesAfterAnAuditDroppedTermination() {
        final RecordingAudit audit = new RecordingAudit(CommandAudit.Disposition.DROPPED, false);
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            client.reply(new CommandReply.Result(client.lastRouteId(),
                    FieldMap.builder().string("id", "O-1").build()));

            assertEquals(1, outbound.events.size(), "the late reply is dropped after the terminal");
            assertInstanceOf(CommandEvent.Timeout.class, outbound.events.get(0));
        }
    }

    /** DEGRADED (the async fallback succeeded) still ACKs — the event is queued, the loss bounded. */
    @Test
    void stillAcksWhenTheAuditDegradedToAsync() {
        final RecordingAudit audit = new RecordingAudit(CommandAudit.Disposition.DEGRADED, false);
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            assertInstanceOf(CommandEvent.Ack.class, outbound.events.get(0), "DEGRADED is still durable");
        }
    }

    /** An audit implementation that THROWS is treated as a drop, not as "audited". */
    @Test
    void treatsAThrowingAuditAsDropped() {
        final RecordingAudit audit = new RecordingAudit(CommandAudit.Disposition.DURABLE, true);
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            assertTrue(outbound.events.stream().noneMatch(e -> e instanceof CommandEvent.Ack),
                    "a throwing audit must fail closed, not ACK");
        }
    }

    /** A hand-off FAILURE still terminates as ROUTING_UNAVAILABLE, even when the audit was dropped. */
    @Test
    void handoffFailureStillWinsOverAnAuditDrop() {
        final RecordingAudit audit = new RecordingAudit(CommandAudit.Disposition.DROPPED, false);
        client.failSend = true;
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            final CommandEvent.Reject reject = outbound.events.stream()
                    .filter(CommandEvent.Reject.class::isInstance).map(CommandEvent.Reject.class::cast)
                    .findFirst().orElseThrow();
            assertEquals(CommandRouter.ROUTING_UNAVAILABLE, reject.code(),
                    "a routing failure is a definite non-execution and outranks the audit drop");
        }
    }

    @Test
    void rejectsUnknownCommandWithoutAck() {
        router(CommandAdmission.ALLOW_ALL).submit(ctx(Set.of("trader")),
                CommandFrame.ungrouped(1, 1L, "cmd.nope", FieldMap.empty()));
        assertEquals("UNKNOWN_COMMAND", onlyReject().code());
        assertTrue(client.sent.isEmpty(), "an unknown command never reaches the transport");
    }

    @Test
    void rejectsWhenAdmissionDenies() {
        router(sessionId -> false).submit(ctx(Set.of("trader")), validFrame());
        assertEquals("RATE_LIMITED", onlyReject().code());
    }

    @Test
    void rejectsMissingRole() {
        router(CommandAdmission.ALLOW_ALL).submit(ctx(Set.of("viewer")), validFrame());
        assertEquals("FORBIDDEN", onlyReject().code());
    }

    @Test
    void rejectsInvalidParamsWithFieldErrors() {
        router(CommandAdmission.ALLOW_ALL).submit(ctx(Set.of("trader")),
                CommandFrame.ungrouped(1, 1L, "cmd.submit-order", FieldMap.builder().int64("qty", 0).build()));
        final CommandEvent.Reject reject = onlyReject();
        assertEquals("VALIDATION", reject.code());
        assertTrue(reject.fieldErrors().stream().anyMatch(e -> e.field().equals("symbol")), "missing required symbol");
        assertTrue(reject.fieldErrors().stream().anyMatch(e -> e.field().equals("qty")), "qty below minimum");
    }

    @Test
    void rejectsRoutingUnavailableWithoutAck() {
        client.failSend = true;
        router(CommandAdmission.ALLOW_ALL).submit(ctx(Set.of("trader")), validFrame());
        assertEquals("ROUTING_UNAVAILABLE", onlyReject().code());
        assertTrue(outbound.events.stream().noneMatch(e -> e instanceof CommandEvent.Ack), "no ACK on routing failure");
    }

    @Test
    void emitsTimeoutWhenNoReply() {
        router(CommandAdmission.ALLOW_ALL).submit(ctx(Set.of("trader")), validFrame());
        scheduler.advance(Duration.ofMillis(1000));
        assertInstanceOf(CommandEvent.Ack.class, outbound.events.get(0));
        assertInstanceOf(CommandEvent.Timeout.class, outbound.events.get(1));
    }

    @Test
    void idempotentDuplicateInFlightIsDroppedThenReEmitsTerminal() {
        final CommandRouter router = router(CommandAdmission.ALLOW_ALL);
        router.submit(ctx(Set.of("trader")), validFrame());
        router.submit(ctx(Set.of("trader")), validFrame());   // duplicate while in flight → dropped
        assertEquals(1, client.sent.size(), "the duplicate is not re-routed");
        assertEquals(1, outbound.events.size(), "only the original ACK");

        client.reply(new CommandReply.Result(client.lastRouteId(), FieldMap.empty()));   // terminal cached
        router.submit(ctx(Set.of("trader")), validFrame());   // duplicate after terminal → re-emit cached
        final long results = outbound.events.stream().filter(e -> e instanceof CommandEvent.Result).count();
        assertEquals(2, results, "the cached terminal is re-emitted to the resubmit");
    }

    @Test
    void reusedCorrelationWithDifferentCommandIsAProtocolViolation() {
        final CommandRouter router = router(CommandAdmission.ALLOW_ALL);
        router.submit(ctx(Set.of("trader")), validFrame());            // correlation 42, cmd.submit-order (in flight)
        // reuse correlation 42 for a different (known, valid) command → protocol violation
        router.submit(ctx(Set.of("trader")), CommandFrame.ungrouped(1, 42L, "cmd.cancel-order", FieldMap.empty()));
        assertTrue(outbound.events.stream().anyMatch(e ->
                e instanceof CommandEvent.Reject r && r.code().equals("PROTOCOL_VIOLATION")));
    }

    @Test
    void exactlyOneTerminalUnderReplyTimeoutRace() throws Exception {
        for (int i = 0; i < 200; i++) {
            final RecordingOutbound out = new RecordingOutbound();
            final FakeClient cl = new FakeClient();
            final ManualScheduler sch = new ManualScheduler();
            final CommandRouter router = new CommandRouter(catalog, cl, CommandAdmission.ALLOW_ALL,
                    new RecordingAudit(), sch, 256, Runnable::run);
            final CommandContext context = new CommandContext("s", "", "u", "market-app", Set.of("trader"), Map.of(),
                    out);
            router.submit(context, CommandFrame.ungrouped(1, i, "cmd.submit-order",
                    FieldMap.builder().string("symbol", "X").int64("qty", 1).build()));
            final UUID route = cl.lastRouteId();
            final CyclicBarrier barrier = new CyclicBarrier(2);
            final Thread replyThread = new Thread(() -> {
                await(barrier);
                cl.reply(new CommandReply.Result(route, FieldMap.empty()));
            });
            final Thread timeoutThread = new Thread(() -> {
                await(barrier);
                sch.advance(Duration.ofMillis(1000));
            });
            replyThread.start();
            timeoutThread.start();
            replyThread.join();
            timeoutThread.join();
            final long terminals = out.events.stream().filter(e ->
                    e instanceof CommandEvent.Result || e instanceof CommandEvent.Timeout
                            || e instanceof CommandEvent.Reject).count();
            assertEquals(1, terminals, "exactly one terminal under the reply/timeout race (iter " + i + ")");
        }
    }

    @Test
    void bufferedReplyBeforeAckIsDrainedAfterAck() {
        client.deferHandoff = true;
        final CommandRouter router = router(CommandAdmission.ALLOW_ALL);
        router.submit(ctx(Set.of("trader")), validFrame());           // audit done; hand-off pending → no ACK yet
        assertTrue(outbound.events.isEmpty(), "no ACK until the hand-off completes");
        client.reply(new CommandReply.Result(client.lastRouteId(), FieldMap.empty()));   // reply before ACK
        assertTrue(outbound.events.isEmpty(), "the early reply is buffered, not emitted");
        client.completeHandoff();                                      // → ACK, then drain the buffered terminal
        assertInstanceOf(CommandEvent.Ack.class, outbound.events.get(0));
        assertInstanceOf(CommandEvent.Result.class, outbound.events.get(1));
        assertEquals(2, outbound.events.size());
    }

    /**
     * The ACK waits for BOTH gates in either order: a hand-off that completes before the submission audit
     * does not ACK on its own, and the audit completing afterwards does. Mutation: drop {@code !auditDone}
     * from the gate → an ACK before the audit's disposition is known.
     */
    @Test
    void aHandoffThatCompletesBeforeTheAuditWaitsForItToAck() {
        final List<Runnable> audits = new ArrayList<>();
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL,
                new RecordingAudit(), scheduler, 256, audits::add)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            assertEquals(1, client.sent.size(), "handed off");
            assertTrue(outbound.events.isEmpty(), "no ACK while the submission audit is outstanding");
            audits.forEach(Runnable::run);
            assertEquals(1, outbound.events.size());
            assertInstanceOf(CommandEvent.Ack.class, outbound.events.get(0), "the audit's completion ACKs");
        }
    }

    /**
     * A hand-off that FAILS before the audit completes is the command's one terminal: the audit landing
     * afterwards ACKs nothing. Before the ACK, the gate's {@code terminal} term is redundant with
     * {@code !handoffDone} (a failed hand-off never sets it), so dropping either one alone survives.
     * Mutation: drop both → an ACK after the ROUTING_UNAVAILABLE reject.
     */
    @Test
    void anAuditCompletingAfterAFailedHandoffDoesNotAck() {
        final List<Runnable> audits = new ArrayList<>();
        client.failSend = true;
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL,
                new RecordingAudit(), scheduler, 256, audits::add)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            assertEquals(CommandRouter.ROUTING_UNAVAILABLE, onlyReject().code());
            audits.forEach(Runnable::run);
            assertEquals(1, outbound.events.size(), "nothing after the terminal");
            assertEquals(CommandRouter.ROUTING_UNAVAILABLE, onlyReject().code());
        }
    }

    /**
     * A REJECT that arrives before the ACK decision is bundled after the ACK, with its code as the
     * audited outcome. Mutation: audit every bundled reply as RESULT → the outcome reads RESULT.
     */
    @Test
    void aBufferedRejectBeforeTheAckIsEmittedAfterItAndAuditedByItsCode() {
        final RecordingAudit audit = new RecordingAudit();
        client.deferHandoff = true;
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit,
                scheduler, 256, Runnable::run)) {
            router.submit(ctx(Set.of("trader")), validFrame());
            client.reply(new CommandReply.Reject(client.lastRouteId(), "INSUFFICIENT_FUNDS", "no", List.of()));
            assertTrue(outbound.events.isEmpty(), "the early reject is buffered, not emitted");
            client.completeHandoff();
            assertEquals(2, outbound.events.size());
            assertInstanceOf(CommandEvent.Ack.class, outbound.events.get(0));
            assertEquals("INSUFFICIENT_FUNDS",
                    assertInstanceOf(CommandEvent.Reject.class, outbound.events.get(1)).code());
            assertEquals(List.of("REJECT:INSUFFICIENT_FUNDS"), audit.outcomes);
        }
    }

    @Test
    void defaultConstructorOwnsAndClosesItsAuditExecutor() {
        try (CommandRouter router = new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL,
                new RecordingAudit(), scheduler)) {
            router.activate(catalog);   // exercise the default-constructed router
        }
        // close() shutting down the owned virtual-thread executor must not throw
    }

    private CommandEvent.Reject onlyReject() {
        assertEquals(1, outbound.events.size(), "exactly one event (the reject)");
        return assertInstanceOf(CommandEvent.Reject.class, outbound.events.get(0));
    }

    private static void await(final CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // --- #335: a sink that throws mid-transition must not leak the in-flight slot or the correlation --------

    @Test
    void aTimeoutWhoseEmitThrowsAnErrorStillFreesTheSlotAndTheCorrelation() {
        final ThrowingOutbound out = new ThrowingOutbound(CommandEvent.Timeout.class, () -> {
            throw new LinkageError("session sink died");
        });
        final RecordingAudit audit = new RecordingAudit();
        final CommandRouter router = oneSlotRouter(audit);
        router.submit(ctxWith(out), validFrame());
        assertThrows(LinkageError.class, () -> scheduler.advance(Duration.ofMillis(1000)),
                "the Error still reaches the timer (and is logged there), it is not swallowed here");
        assertEquals(List.of("TIMEOUT"), audit.outcomes, "the decided outcome is audited though its emit threw");

        router.submit(ctxWith(out), secondFrame());
        assertEquals(2, client.sent.size(), "the slot was freed: the next command is routed, not RATE_LIMITED");

        scheduler.advance(Duration.ofMillis(2000));   // the first command's correlation TTL (2 x timeout)
        router.submit(ctxWith(out), validFrame());
        assertEquals(3, client.sent.size(), "the correlation was evicted: its reuse routes afresh");
    }

    @Test
    void aReplyWhoseOutcomeAuditThrowsStillFreesTheSlot() {
        final AtomicBoolean thrown = new AtomicBoolean();
        final CommandRouter router = oneSlotRouter(new CommandAudit() {
            @Override
            public Disposition captureSubmission(final Submission submission) {
                return Disposition.DURABLE;
            }

            @Override
            public void recordOutcome(final Outcome outcome) {
                if (thrown.compareAndSet(false, true)) {   // only the first: a later RATE_LIMITED reject audits
                    throw new IllegalStateException("audit backend down");
                }
            }
        });
        router.submit(ctx(Set.of("trader")), validFrame());
        assertThrows(IllegalStateException.class,
                () -> client.reply(new CommandReply.Result(client.lastRouteId(), FieldMap.empty())));
        assertInstanceOf(CommandEvent.Result.class, outbound.events.get(1), "the Result was still delivered");

        router.submit(ctx(Set.of("trader")), secondFrame());
        assertEquals(2, client.sent.size(), "the slot was freed: the next command is routed, not RATE_LIMITED");
    }

    @Test
    void anAckWhoseEmitThrowsStillArmsTheDeadline() {
        final ThrowingOutbound out = new ThrowingOutbound(CommandEvent.Ack.class, () -> {
            throw new IllegalStateException("socket closed mid-send");
        });
        final CommandRouter router = oneSlotRouter(new RecordingAudit());
        final List<LogRecord> logged = captureRouterLog(
                () -> router.submit(ctxWith(out), validFrame()));   // the ACK runs in the hand-off's whenComplete
        assertEquals(1, logged.size(), "nobody reads whenComplete's stage, so the throw is logged: " + logged);
        assertEquals(Level.WARNING, logged.get(0).getLevel());
        assertInstanceOf(IllegalStateException.class, logged.get(0).getThrown(), "with its stack trace");

        scheduler.advance(Duration.ofMillis(1000));
        assertInstanceOf(CommandEvent.Timeout.class, out.events.get(0), "the command still times out");
        router.submit(ctxWith(out), secondFrame());
        assertEquals(2, client.sent.size(), "the slot was freed: the next command is routed, not RATE_LIMITED");
    }

    @Test
    void aSubmissionAuditThatThrowsAnErrorFailsClosedAndFreesTheSlot() {
        final CommandRouter router = oneSlotRouter(new CommandAudit() {
            @Override
            public Disposition captureSubmission(final Submission submission) {
                if (client.sent.isEmpty()) {   // the first command only: its audit runs before its send
                    throw new LinkageError("audit backend died");
                }
                return Disposition.DURABLE;
            }

            @Override
            public void recordOutcome(final Outcome outcome) {
                // not under test
            }
        });
        router.submit(ctx(Set.of("trader")), validFrame());
        assertInstanceOf(CommandEvent.Timeout.class, outbound.events.get(0), "a dropped audit ends the command");

        router.submit(ctx(Set.of("trader")), secondFrame());
        assertEquals(2, client.sent.size(), "the slot was freed: the next command is routed, not RATE_LIMITED");
        assertInstanceOf(CommandEvent.Ack.class, outbound.events.get(1), "and it is audited and ACKed");
    }

    @Test
    void aSecondThrowWhileSettlingIsSuppressedIntoTheFirst() {
        final CommandOutbound out = event -> {
            if (event instanceof CommandEvent.Ack) {
                // a reply races the ACK emit (buffered: the ACK is not yet observed), then the emit dies
                client.reply(new CommandReply.Result(client.lastRouteId(), FieldMap.empty()));
                throw new LinkageError("ACK emit died");
            }
            throw new IllegalStateException("Result emit failed too");
        };
        final CommandRouter router = oneSlotRouter(new RecordingAudit());
        final List<LogRecord> logged = captureRouterLog(
                () -> router.submit(ctxWith(out), validFrame()));   // settle drains the reply; its emit throws
        assertEquals(1, logged.size(), "one log line: " + logged);
        assertEquals(Level.SEVERE, logged.get(0).getLevel(), "the first throw, an Error, is the one reported");
        final Throwable thrown = logged.get(0).getThrown();
        assertInstanceOf(LinkageError.class, thrown);
        assertEquals(1, thrown.getSuppressed().length, "the later throw is kept, not lost");
        assertInstanceOf(IllegalStateException.class, thrown.getSuppressed()[0]);

        router.submit(ctxWith(event -> { }), secondFrame());
        assertEquals(2, client.sent.size(), "the drained terminal still freed the slot");
    }

    @Test
    void anOutcomeAuditThatThrowsAfterAThrowingEmitIsSuppressedIntoTheEmitsThrow() {
        final ThrowingOutbound out = new ThrowingOutbound(CommandEvent.Timeout.class, () -> {
            throw new LinkageError("session sink died");
        });
        final CommandRouter router = oneSlotRouter(new CommandAudit() {
            @Override
            public Disposition captureSubmission(final Submission submission) {
                return Disposition.DURABLE;
            }

            @Override
            public void recordOutcome(final Outcome outcome) {
                if ("TIMEOUT".equals(outcome.result())) {
                    throw new IllegalStateException("audit backend down");
                }
            }
        });
        router.submit(ctxWith(out), validFrame());
        final LinkageError thrown = assertThrows(LinkageError.class,
                () -> scheduler.advance(Duration.ofMillis(1000)), "the emit's throw is the one reported");
        assertEquals(1, thrown.getSuppressed().length, "the audit's throw is kept, not lost");
        assertInstanceOf(IllegalStateException.class, thrown.getSuppressed()[0]);
        router.submit(ctxWith(out), secondFrame());
        assertEquals(2, client.sent.size(), "the slot was freed: the next command is routed, not RATE_LIMITED");
    }

    @Test
    void aSendThatThrowsSynchronouslyIsAFailedHandoffAndFreesTheSlot() {
        final CommandRouter router = oneSlotRouter(new RecordingAudit());
        client.throwOnSend = true;
        final List<LogRecord> logged = captureRouterLog(() -> router.submit(ctx(Set.of("trader")), validFrame()));
        assertEquals(1, logged.size(), "the throw is logged: " + logged);
        final CommandEvent.Reject reject = assertInstanceOf(CommandEvent.Reject.class, outbound.events.get(0));
        assertEquals(CommandRouter.ROUTING_UNAVAILABLE, reject.code());

        client.throwOnSend = false;
        router.submit(ctx(Set.of("trader")), secondFrame());
        assertEquals(2, client.sent.size(), "the slot was freed: the next command is routed, not RATE_LIMITED");
    }

    private static List<LogRecord> captureRouterLog(final Runnable body) {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord logRecord) {
                records.add(logRecord);
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing held
            }
        };
        final Logger logger = Logger.getLogger(CommandRouter.class.getName());
        logger.addHandler(capture);
        try {
            body.run();
        } finally {
            logger.removeHandler(capture);
        }
        return records;
    }

    private CommandRouter oneSlotRouter(final CommandAudit audit) {
        return new CommandRouter(catalog, client, CommandAdmission.ALLOW_ALL, audit, scheduler, 1, Runnable::run);
    }

    private static CommandContext ctxWith(final CommandOutbound sink) {
        return new CommandContext("sess-1", "203.0.113.9", "trader-1", "market-app", Set.of("trader"), Map.of(), sink);
    }

    private static CommandFrame secondFrame() {
        return CommandFrame.ungrouped(1, 43L, "cmd.cancel-order", FieldMap.empty());
    }

    // --- test doubles --------------------------------------------------------------------------------

    private static final class RecordingOutbound implements CommandOutbound {
        private final List<CommandEvent> events = new CopyOnWriteArrayList<>();

        @Override
        public void emit(final CommandEvent event) {
            events.add(event);
        }
    }

    /** Records events AFTER running a per-emit hook — lets a test deliver a reply mid-ACK-emit (#95). */
    private static final class RaceOutbound implements CommandOutbound {
        private final List<CommandEvent> events = new CopyOnWriteArrayList<>();
        private final Consumer<CommandEvent> onEmit;

        RaceOutbound(final Consumer<CommandEvent> hook) {
            this.onEmit = hook;
        }

        @Override
        public void emit(final CommandEvent event) {
            onEmit.accept(event);   // a "concurrent" reply may land here, during this emit
            events.add(event);      // recorded AFTER, so a reply-terminal emitted in the hook orders first
        }
    }

    /** Runs {@code failure} on the FIRST emit of {@code failing}'s type instead of recording it (#335). */
    private static final class ThrowingOutbound implements CommandOutbound {
        private final List<CommandEvent> events = new CopyOnWriteArrayList<>();
        private final Class<? extends CommandEvent> failing;
        private final Runnable failure;
        private final AtomicBoolean failed = new AtomicBoolean();

        ThrowingOutbound(final Class<? extends CommandEvent> failingType, final Runnable thrower) {
            this.failing = failingType;
            this.failure = thrower;
        }

        @Override
        public void emit(final CommandEvent event) {
            if (failing.isInstance(event) && failed.compareAndSet(false, true)) {
                failure.run();
            }
            events.add(event);
        }
    }

    private static final class FakeClient implements CommandClient {
        private final List<Consumer<CommandReply>> consumers = new CopyOnWriteArrayList<>();
        private final List<CommandEnvelope> sent = new CopyOnWriteArrayList<>();
        private final List<CompletableFuture<Void>> pending = new CopyOnWriteArrayList<>();
        private volatile boolean failSend;
        private volatile boolean deferHandoff;
        private volatile boolean throwOnSend;

        @Override
        public CompletionStage<Void> send(final String adapterGroup, final CommandEnvelope command) {
            sent.add(command);
            if (throwOnSend) {
                throw new RejectedExecutionException("executor shut down");
            }
            if (failSend) {
                return CompletableFuture.failedFuture(new IllegalStateException("no route"));
            }
            if (deferHandoff) {
                final CompletableFuture<Void> handoff = new CompletableFuture<>();
                pending.add(handoff);
                return handoff;
            }
            return CompletableFuture.completedFuture(null);
        }

        void completeHandoff() {
            pending.forEach(handoff -> handoff.complete(null));
        }

        @Override
        public AutoCloseable onReply(final Consumer<CommandReply> handler) {
            consumers.add(handler);
            return () -> consumers.remove(handler);
        }

        void reply(final CommandReply reply) {
            consumers.forEach(consumer -> consumer.accept(reply));
        }

        UUID lastRouteId() {
            return sent.get(sent.size() - 1).routeId();
        }
    }

    private static final class ManualScheduler implements DeadlineScheduler {
        private final List<Scheduled> tasks = new CopyOnWriteArrayList<>();
        private volatile long now;

        private record Scheduled(Runnable task, long dueNanos, AtomicBoolean cancelled) {
        }

        @Override
        public long nowNanos() {
            return now;
        }

        @Override
        public Cancellable schedule(final Runnable task, final Duration delay) {
            final Scheduled scheduled = new Scheduled(task, now + delay.toNanos(), new AtomicBoolean());
            tasks.add(scheduled);
            return () -> scheduled.cancelled().set(true);
        }

        void advance(final Duration delta) {
            now += delta.toNanos();
            for (final Scheduled scheduled : List.copyOf(tasks)) {
                if (!scheduled.cancelled().get() && scheduled.dueNanos() <= now && tasks.remove(scheduled)) {
                    scheduled.task().run();
                }
            }
        }
    }

    private static final class RecordingAudit implements CommandAudit {

        private final Disposition disposition;
        private final boolean throwOnCapture;
        private final List<String> outcomes = new ArrayList<>();
        private final List<String> submissionGroupIds = new ArrayList<>();
        private final List<String> submissionSources = new ArrayList<>();

        RecordingAudit() {
            this(Disposition.DURABLE, false);
        }

        RecordingAudit(final Disposition submissionDisposition, final boolean shouldThrow) {
            this.disposition = submissionDisposition;
            this.throwOnCapture = shouldThrow;
        }

        @Override
        public Disposition captureSubmission(final Submission submission) {
            submissionGroupIds.add(submission.groupId());
            submissionSources.add(submission.sourceIp());
            if (throwOnCapture) {
                throw new IllegalStateException("audit backend down");
            }
            return disposition;
        }

        @Override
        public void recordOutcome(final Outcome outcome) {
            outcomes.add(outcome.result());
        }
    }
}
