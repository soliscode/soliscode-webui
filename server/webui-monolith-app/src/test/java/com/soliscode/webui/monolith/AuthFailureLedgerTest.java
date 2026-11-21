/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSeverity;
import com.soliscode.webui.repository.AuditSink;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-0044: refusals and token failures are counted at once, and audited one row per window.
 *
 * <p>Every ledger here owns its budget, executor and clock: the static {@code SwpEndpoint.PRE_AUTH_LOG}
 * is never touched, and the JVM-wide {@code instance} is put back after each test, because cached
 * Spring contexts in this same JVM have live ledgers of their own.
 */
class AuthFailureLedgerTest {

    private final List<AuditEvent> written = new ArrayList<>();
    private final AuditSink sink = new AuditSink() {
        @Override
        public void write(final List<AuditEvent> batch) {
            synchronized (written) {
                written.addAll(batch);
            }
        }

        @Override
        public void writeSync(final AuditEvent event) {
            write(List.of(event));
        }
    };
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AuditGateway gateway = new AuditGateway(sink, registry);
    private final AtomicLong nowMicros = new AtomicLong(1_000_000L);
    private final LogBudget budget = new LogBudget(1, 60_000_000_000L, System::nanoTime);
    private final List<AuthFailureLedger> started = new ArrayList<>();
    private AuthFailureLedger previous;

    @BeforeEach
    void rememberTheLiveLedger() {
        previous = AuthFailureLedger.instance();
    }

    @AfterEach
    void putItBack() {
        started.forEach(AuthFailureLedger::stop);
        AuthFailureLedger.registerForTest(previous);
    }

    /** A ledger that is never started: no schedule, no registration — {@code tick()} driven by hand. */
    private AuthFailureLedger idle() {
        return new AuthFailureLedger(gateway, registry, budget, 60_000L,
                Executors.newSingleThreadScheduledExecutor(), nowMicros::get);
    }

    private AuthFailureLedger live(final long windowMs) {
        final AuthFailureLedger ledger = new AuthFailureLedger(gateway, registry, budget, windowMs,
                Executors.newSingleThreadScheduledExecutor(), nowMicros::get);
        ledger.start();
        started.add(ledger);
        return ledger;
    }

    private List<AuditEvent> windows() {
        synchronized (written) {
            return written.stream().filter(e -> "auth.failure.window".equals(e.action())).toList();
        }
    }

    @Test
    void refusalsAndFailuresAreCountedTheMomentTheyHappen() {
        final AuthFailureLedger ledger = idle();
        ledger.refused("unauthenticated");
        ledger.refused("unauthenticated");
        ledger.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.EXPIRED, "203.0.113.9");
        assertEquals(2.0, registry.counter(Metrics.SWP_HANDSHAKE_REFUSED, Metrics.TAG_REASON, "unauthenticated")
                .count());
        assertEquals(1.0, registry.counter(Metrics.AUTH_FAILURES, Metrics.TAG_PHASE, Metrics.PHASE_HELLO,
                Metrics.TAG_REASON, "expired").count());
        assertTrue(windows().isEmpty(), "counted now, audited only at the tick");
    }

    @Test
    void aWindowIsOneRowByPhaseAndReasonAndAnEmptyWindowIsNone() throws Exception {
        final AuthFailureLedger ledger = idle();
        ledger.tick();
        assertTrue(windows().isEmpty(), "an empty window writes nothing");

        for (int i = 0; i < 3; i++) {
            ledger.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.KEY_NOT_FOUND, "203.0.113.9");
        }
        ledger.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.EXPIRED, "203.0.113.9");
        ledger.authFailed(Metrics.PHASE_REFRESH, TokenValidationException.Reason.IDENTITY_MISMATCH, "203.0.113.9");
        nowMicros.addAndGet(60_000_000L);
        ledger.tick();

        assertEquals(1, windows().size(), "one row however many attempts");
        final AuditEvent row = windows().get(0);
        assertEquals(AuditSeverity.WARNING, row.severity());
        assertEquals("", row.userId(), "no identity before authentication");
        final JsonNode detail = new ObjectMapper().readTree(row.detailJson());
        assertEquals(3, detail.path("byPhase").path("hello").path("key_not_found").asLong());
        assertEquals(1, detail.path("byPhase").path("hello").path("expired").asLong());
        assertEquals(1, detail.path("byPhase").path("refresh").path("identity_mismatch").asLong());
        assertTrue(detail.path("byPhase").path("hello").path("malformed").isMissingNode(), "zeros omitted");
        assertEquals(1_000_000L, detail.path("windowStartMicros").asLong());
        assertEquals(61_000_000L, detail.path("windowEndMicros").asLong());

        ledger.tick();
        assertEquals(1, windows().size(), "drained: the next window starts at zero");
    }

    @Test
    void noIncrementIsLostOrCountedTwiceWhileTicksRunConcurrently() throws Exception {
        // The arrays are never replaced, only drained with sumThenReset: each increment lands in exactly
        // one window. Replace them instead and the sum over windows comes up short.
        final AuthFailureLedger ledger = idle();
        final int threads = 8;
        final int each = 20_000;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch go = new CountDownLatch(1);
        for (int t = 0; t < threads; t++) {
            pool.execute(() -> {
                try {
                    go.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < each; i++) {
                    ledger.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.MISSING, "203.0.113.9");
                }
            });
        }
        go.countDown();
        pool.shutdown();
        while (!pool.awaitTermination(1, TimeUnit.MILLISECONDS)) {
            ledger.tick();
        }
        ledger.tick();
        long total = 0;
        for (final AuditEvent row : windows()) {
            total += new ObjectMapper().readTree(row.detailJson()).path("byPhase").path("hello").path("missing")
                    .asLong();
        }
        assertEquals((long) threads * each, total);
    }

    @Test
    void theFirstTickIsAWholeWindowAwayNeverAtStart() {
        final AuthFailureLedger ledger = live(600_000L);
        assertTrue(ledger.nextTickDelayMs() > 590_000L,
                "a tick at start would race a test spending the shared log budget: " + ledger.nextTickDelayMs());
    }

    @Test
    void onlyTheLiveLedgerTakesTheLogBudgetsDebt() {
        budget.admit();
        budget.admit();   // suppressed
        budget.admit();   // suppressed
        final AuthFailureLedger stale = live(600_000L);
        final AuthFailureLedger current = live(600_000L);   // started last: the live one
        assertSame(current, AuthFailureLedger.instance());
        try (CapturedLog captured = CapturedLog.of(AuthFailureLedger.class)) {
            stale.tick();
            assertTrue(captured.lines().isEmpty(), "another context's ledger took the debt: " + captured.lines());
            current.tick();
            assertEquals(List.of("INFO 2 pre-handshake log lines suppressed"), captured.lines());
        }
        assertEquals(0, budget.takeSuppressed(), "reported once, then reset");
    }

    @Test
    void shutdownWritesTheLastPartialWindowAndUnregistersOnlyItself() {
        final AuthFailureLedger other = live(600_000L);
        final AuthFailureLedger closing = live(600_000L);
        closing.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.MALFORMED, "203.0.113.9");
        AuthFailureLedger.registerForTest(other);   // a newer context is live now
        closing.stop();
        started.remove(closing);
        assertEquals(1, windows().size(), "the last partial window is written at shutdown");
        assertSame(other, AuthFailureLedger.instance(), "a closing ledger must not unregister another");
        other.stop();
        started.remove(other);
        assertNull(AuthFailureLedger.instance());
    }

    @Test
    void theLiveLedgersStopReportsTheBudgetsLastDebtAndAStaleOnesDoesNot() {
        // After shutdown there is no "next admitted line": the final tick is the last chance.
        budget.admit();
        budget.admit();   // suppressed: 1
        final AuthFailureLedger stale = live(600_000L);
        final AuthFailureLedger current = live(600_000L);
        try (CapturedLog captured = CapturedLog.of(AuthFailureLedger.class)) {
            stale.stop();
            started.remove(stale);
            assertTrue(captured.lines().isEmpty(), "a ledger that was not live took the debt: " + captured.lines());
            current.stop();
            started.remove(current);
            assertEquals(List.of("INFO 1 pre-handshake log lines suppressed"), captured.lines());
        }
    }

    @Test
    void aWindowThatIsNotPositiveRefusesToStartNamingTheProperty() {
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new AuthFailureLedger(gateway, registry, budget, 0L,
                        Executors.newSingleThreadScheduledExecutor(), nowMicros::get));
        assertNotNull(refused.getMessage());
        assertTrue(refused.getMessage().contains(AuthFailureLedger.WINDOW_PROPERTY));
    }

    @Test
    void anUnstartedLedgerHasNoTickToReport() {
        // `ticking` is null until start() schedules it; asking before then is refused by name, not an NPE.
        final IllegalStateException refused = assertThrows(IllegalStateException.class, idle()::nextTickDelayMs);
        assertEquals("no tick is scheduled before start()", refused.getMessage());
    }

    /** ADR-0053 D6: the row names where its failures came from, bounded, and carries no address itself. */
    @Test
    void aWindowCountsItsSourcesAndTheHeavyHitterLeadsEvenPastTheCap() throws Exception {
        final AuthFailureLedger ledger = idle();
        for (int i = 0; i < SourceSummary.CAPACITY; i++) {
            ledger.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.MALFORMED, "10.0." + i / 256
                    + "." + i % 256);
        }
        for (int i = 0; i < 50; i++) {
            ledger.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.EXPIRED, "203.0.113.9");
        }
        ledger.authFailed(Metrics.PHASE_REFRESH, TokenValidationException.Reason.EXPIRED, "203.0.113.9");
        ledger.tick();

        final AuditEvent row = windows().get(0);
        assertEquals("", row.sourceIp(), "a window has no one socket");
        final JsonNode sources = new ObjectMapper().readTree(row.detailJson()).path("sources");
        assertEquals(SourceSummary.CAPACITY, sources.path("distinct").asInt());
        assertTrue(sources.path("saturated").asBoolean());
        assertEquals(SourceSummary.TOP, sources.path("top").size());
        final JsonNode top = sources.path("top").get(0);
        assertEquals("203.0.113.9", top.path("address").asText());
        assertEquals(51, top.path("count").asLong() - top.path("error").asLong(),
                "both phases count, and its floor is exactly its own failures");

        ledger.authFailed(Metrics.PHASE_HELLO, TokenValidationException.Reason.EXPIRED, "198.51.100.7");
        ledger.tick();
        final JsonNode next = new ObjectMapper().readTree(windows().get(1).detailJson()).path("sources");
        assertEquals(1, next.path("distinct").asInt(), "the next window starts fresh");
        assertTrue(next.path("saturated").isMissingNode(), "and exact");
        assertTrue(next.path("top").get(0).path("error").isMissingNode(), "no error while exact");
    }
}
