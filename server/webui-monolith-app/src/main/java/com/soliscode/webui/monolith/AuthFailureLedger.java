/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.soliscode.webui.observability.Metrics;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Counts every refusal and token failure as it happens, and audits auth failures once per WINDOW
 * (ADR-0044).
 *
 * <p><strong>Why a window and not a row per attempt.</strong> A failed HELLO can be caused by anyone. A
 * durable insert per attempt would be the attacker's to multiply; an async one would compete for the one
 * audit buffer every other event shares, so legitimate records would drop as {@code overflow}. So the
 * counters are exact and immediate, and the audit table gets one row per window per instance, however
 * many attempts there were.
 *
 * <p><strong>Never loses a count to a tick.</strong> The cells are FIXED and drained with
 * {@code sumThenReset}, which hands each increment to exactly one window. Swapping a map reference
 * instead would lose every increment made through the old one after it was summed.
 *
 * <p><strong>Ordering is the container's, not luck's.</strong> {@link AuditGateway} is a constructor
 * dependency, so Spring destroys this before the gateway, the audit sink and the {@code DataSource}
 * behind it, and the final tick at shutdown has somewhere to write.
 */
@Component
public final class AuthFailureLedger {

    static final String WINDOW_PROPERTY = "webui.audit.auth-failure-window-ms";
    static final long DEFAULT_WINDOW_MS = 60_000L;

    private static final Logger LOG = LoggerFactory.getLogger(AuthFailureLedger.class);
    private static final AtomicReference<@Nullable AuthFailureLedger> INSTANCE = new AtomicReference<>();

    private final AuditGateway gateway;
    private final MeterRegistry registry;
    private final LogBudget logBudget;
    private final long windowMs;
    private final ScheduledExecutorService scheduler;
    private final LongSupplier clockMicros;
    private final Map<TokenValidationException.Reason, LongAdder> hello = cells();
    private final Map<TokenValidationException.Reason, LongAdder> refresh = cells();
    /**
     * Where this window's failures came from (ADR-0053 D6). Guarded by itself: {@link #authFailed} and the
     * tick's drain each hold it briefly. The fixed cells above are NOT behind it, so the exact per-reason
     * counts stay lock-free; a failure racing the tick can put its count and its source in adjacent windows.
     */
    private final SourceSummary sources = new SourceSummary();
    private long windowStartMicros;
    /** The scheduled tick: null until {@link #start()} schedules it. */
    private @Nullable ScheduledFuture<?> ticking;

    /**
     * The Spring constructor: the window from {@code webui.audit.auth-failure-window-ms} (default one
     * minute), the pre-auth log budget, a daemon scheduler thread and the wall clock.
     *
     * @param env           the environment the window length is read from
     * @param auditGateway  where each window's auth-failure row is audited
     * @param meterRegistry where the per-reason failure counters are registered
     * @throws IllegalArgumentException if the configured window is not positive
     */
    @Autowired
    public AuthFailureLedger(final Environment env, final AuditGateway auditGateway,
            final MeterRegistry meterRegistry) {
        this(auditGateway, meterRegistry, SwpEndpoint.PRE_AUTH_LOG, windowOf(env),
                Executors.newSingleThreadScheduledExecutor(r -> {
                    final Thread t = new Thread(r, "auth-failure-ledger");
                    t.setDaemon(true);
                    return t;
                }),
                () -> System.currentTimeMillis() * 1000L);
    }

    /** With everything a test needs to own: the budget, the window, the executor and the clock. */
    AuthFailureLedger(final AuditGateway auditGateway, final MeterRegistry meterRegistry,
            final LogBudget budget, final long windowLengthMs, final ScheduledExecutorService executor,
            final LongSupplier nowMicros) {
        if (windowLengthMs <= 0) {
            throw new IllegalArgumentException(WINDOW_PROPERTY + " must be > 0, got " + windowLengthMs);
        }
        this.gateway = auditGateway;
        this.registry = meterRegistry;
        this.logBudget = budget;
        this.windowMs = windowLengthMs;
        this.scheduler = executor;
        this.clockMicros = nowMicros;
        this.windowStartMicros = nowMicros.getAsLong();
    }

    private static long windowOf(final Environment env) {
        return env.getProperty(WINDOW_PROPERTY, Long.class, DEFAULT_WINDOW_MS);
    }

    /** One cell per reason, all created here and never added or removed after (so reads need no lock). */
    private static Map<TokenValidationException.Reason, LongAdder> cells() {
        final Map<TokenValidationException.Reason, LongAdder> cells =
                new EnumMap<>(TokenValidationException.Reason.class);
        for (final TokenValidationException.Reason reason : TokenValidationException.Reason.values()) {
            cells.put(reason, new LongAdder());
        }
        return cells;
    }

    /**
     * Registers this as the live ledger and starts the tick, one WINDOW from now — never at 0: a tick at
     * start would run while a test is still resetting and spending the shared log budget.
     */
    @PostConstruct
    void start() {
        INSTANCE.set(this);
        ticking = scheduler.scheduleAtFixedRate(() -> safeTick(INSTANCE.get() == this), windowMs, windowMs,
                TimeUnit.MILLISECONDS);
    }

    /** The live ledger, or null before startup and after shutdown. Read it when recording, never cache it. */
    static @Nullable AuthFailureLedger instance() {
        return INSTANCE.get();
    }

    /** Make {@code ledger} the live one (or none): for tests that must put back what they displaced. */
    static void registerForTest(final @Nullable AuthFailureLedger ledger) {
        INSTANCE.set(ledger);
    }

    /** A connection refused before its handshake, by its fixed refusal tag. Cannot throw. */
    void refused(final String refusalTag) {
        registry.counter(Metrics.SWP_HANDSHAKE_REFUSED, Metrics.TAG_REASON, refusalTag).increment();
    }

    /**
     * A token failure, counted now and audited in this window with its source. Cannot throw.
     *
     * @param sourceAddress the failing socket's normalised address ({@link SourceAddress#of})
     */
    void authFailed(final String phase, final TokenValidationException.Reason reason, final String sourceAddress) {
        registry.counter(Metrics.AUTH_FAILURES, Metrics.TAG_PHASE, phase, Metrics.TAG_REASON, reason.tag())
                .increment();
        Objects.requireNonNull((Metrics.PHASE_REFRESH.equals(phase) ? refresh : hello).get(reason),
                "cells() creates a cell for every Reason, and nothing adds or removes one").increment();
        synchronized (sources) {
            sources.add(sourceAddress);
        }
    }

    /** How long until the next scheduled tick, for the test that pins the initial delay. */
    long nextTickDelayMs() {
        final ScheduledFuture<?> scheduled = ticking;
        if (scheduled == null) {
            throw new IllegalStateException("no tick is scheduled before start()");
        }
        return scheduled.getDelay(TimeUnit.MILLISECONDS);
    }

    /**
     * Close the window: one audit row if anything failed in it, nothing if not; and, for the LIVE ledger
     * only, report the log budget's suppressed lines. The budget is one static per JVM, and a JVM can
     * hold several contexts (a test run's cache); a ledger that is not the live one must not take
     * another context's debt.
     */
    void tick() {
        tick(INSTANCE.get() == this);
    }

    /** @param takeDebt whether this ledger may report the shared log budget's debt (it is the live one) */
    private synchronized void tick(final boolean takeDebt) {
        final long end = clockMicros.getAsLong();
        final Map<String, Map<String, Long>> byPhase = new LinkedHashMap<>();
        drain(Metrics.PHASE_HELLO, hello, byPhase);
        drain(Metrics.PHASE_REFRESH, refresh, byPhase);
        if (!byPhase.isEmpty()) {
            // Drained only with a row to write: a source that raced ahead of its count stays for the next.
            final SourceSummary.Snapshot from;
            synchronized (sources) {
                from = sources.drain();
            }
            gateway.recordAuthFailureWindow(windowStartMicros, end, byPhase, from);
        }
        windowStartMicros = end;
        if (takeDebt) {
            final long suppressed = logBudget.takeSuppressed();
            if (suppressed > 0) {
                LOG.info("{} pre-handshake log lines suppressed", suppressed);
            }
        }
    }

    private static void drain(final String phase, final Map<TokenValidationException.Reason, LongAdder> cells,
            final Map<String, Map<String, Long>> into) {
        final Map<String, Long> counts = new LinkedHashMap<>();
        for (final Map.Entry<TokenValidationException.Reason, LongAdder> cell : cells.entrySet()) {
            final long n = cell.getValue().sumThenReset();
            if (n > 0) {
                counts.put(cell.getKey().tag(), n);
            }
        }
        if (!counts.isEmpty()) {
            into.put(phase, counts);
        }
    }

    /**
     * A periodic task that throws is silently cancelled by its executor: never let an exception escape.
     * An {@code Error} still does, deliberately — a JVM in that state has worse problems than a lost
     * schedule, and swallowing it would hide them.
     */
    private void safeTick(final boolean takeDebt) {
        try {
            tick(takeDebt);
        } catch (final RuntimeException e) {
            LOG.warn("auth failure window not recorded", e);
        }
    }

    /**
     * Unregister (only if still the live ledger: a closing context must not unregister another), let a
     * tick in flight finish its write, then write the last partial window.
     */
    @PreDestroy
    void stop() {
        // Atomic: a context starting between a check and a write must not be unregistered. Remember
        // whether this was live: the final tick must still report the budget's debt — after shutdown
        // there is no "next admitted line" to carry it.
        final boolean wasLive = INSTANCE.compareAndSet(this, null);
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("auth failure ledger: a tick outlived the shutdown wait; the final tick runs anyway");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        safeTick(wasLive);
    }
}
