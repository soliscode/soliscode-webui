/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The host half of the §6 refusal seam (ADR-0035 slice 8).
 *
 * <p>What is being pinned is almost entirely the ways of NOT getting an answer. The seam's whole
 * ruling is that a missing source, a missing instance, a throw, a blown deadline and an exhausted
 * permit pool all mean "serve the subscription" — because containment is on the read path and this is
 * only the sentence a user is shown. Four of those five look identical to a seam that was never wired,
 * which is why each is asserted alongside a case where the same plugin DOES refuse.
 */
@Timeout(60)
final class ScopeRefusalAskTest {

    private static final String TABLE = "files";
    private static final String SOURCE = "fs";
    /** Mirrors DefaultPluginHost.MAX_CONCURRENT_REFUSAL_ASKS, which is private and should stay so. */
    private static final int MAX_ASKS = 64;

    private final InProcTransport transport = new InProcTransport();
    private volatile DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        RefusingTestPlugin.reset();
        if (host != null) {
            host.close();
        }
        transport.close();
    }

    /** A host serving one scoped table from a plugin that answers refusals. */
    private void startRefusingSource() {
        final PluginDescriptor descriptor = new PluginDescriptor(RefusingTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 4, 0), Set.of(Capability.SNAPSHOT), Set.of(), null,
                Set.of("dir"), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, RefusingTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        final TableSpec scoped = new TableSpec(TABLE, List.of("dir"),
                TableSpec.of(TABLE, List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")));
        host.startSource(new SourceDefinition(SOURCE, RefusingTestPlugin.PLUGIN_ID, Map.of(),
                List.of(scoped)));
    }

    private static TableScope scope(final String dir) {
        return new TableScope(TABLE, FieldMap.builder().put("dir", dir).build());
    }

    private Optional<String> ask(final TableScope... scopes) {
        return host.refuseScopes(List.of(scopes)).map(DefaultPluginHost.ScopeRefusal::reason);
    }

    /** The plugin's reason reaches the caller, with the table that refused. */
    @Test
    void aRefusalIsReturnedWithTheTableThatRefusedIt() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;
        RefusingTestPlugin.reason = "'dir' is not a directory this source can read";

        final DefaultPluginHost.ScopeRefusal refusal =
                host.refuseScopes(List.of(scope("../etc"))).orElseThrow();

        assertEquals(TABLE, refusal.tableId(), "the answer names WHO refused, not who asked");
        assertEquals("'dir' is not a directory this source can read", refusal.reason());
    }

    /**
     * The ACCEPT direction, on the same plugin, so none of the fail-open assertions below can pass
     * against a seam that is simply never consulted.
     */
    @Test
    void aPermittedScopeIsNotRefused() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.SILENT;

        assertEquals(Optional.empty(), ask(scope("sub")));
        assertEquals(1, RefusingTestPlugin.ASKED.get(), "...and it was genuinely asked");
    }

    /** A plugin's string is not the framework's to trust: it is bounded before it can reach a frame. */
    @Test
    void aReasonIsTruncatedBeforeItCanReachAFrame() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;
        RefusingTestPlugin.reason = "x".repeat(10_000);

        final String reason = ask(scope("../etc")).orElseThrow();

        assertEquals(256, reason.length(), "bounded at 256 characters");
        assertTrue(reason.endsWith("…"), "and visibly cut, rather than silently shortened");
    }

    /** A throwing plugin is contained, and its subscription is served. */
    @Test
    void aThrowIsContainedAndTheSubscriptionIsServed() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.THROW;

        assertEquals(Optional.empty(), ask(scope("../etc")));
        assertEquals(1, RefusingTestPlugin.ASKED.get(), "the plugin WAS asked; its answer was a throw");
    }

    /**
     * A plugin that blocks past the deadline is abandoned, and its subscription is served.
     *
     * <p>The plugin waits on a latch rather than sleeping, so this asserts that the HOST gave up
     * rather than that a sleep expired — the distinction the whole deadline exists for.
     */
    @Test
    void anAnswerThatBlowsTheDeadlineIsAbandonedAndTheSubscriptionIsServed() {
        startRefusingSource();
        host.setScopeRefusalTimeout(Duration.ofMillis(50));
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.HANG;

        try {
            final long start = System.nanoTime();
            final Optional<String> answer = ask(scope("../etc"));
            final Duration waited = Duration.ofNanos(System.nanoTime() - start);

            assertEquals(Optional.empty(), answer, "no answer means serve it");
            // Millis, not `toSeconds() < 5`, which TRUNCATES — anything under 4.999s would pass
            // against a 50ms deadline, including no deadline being applied at all.
            assertTrue(waited.toMillis() < 1_000, "the caller was not held by the plugin: " + waited);
        } finally {
            // In a finally, and the class carries a @Timeout: without the deadline this ask blocks on
            // the latch forever, and a regression that HANGS the build is worse than one that fails it.
            RefusingTestPlugin.released.countDown();
        }
    }

    /**
     * Permits come back, so the leak bound cannot silently turn the feature off.
     *
     * <p>The failure this guards is invisible and permanent: an early {@code continue} added between
     * the {@code tryAcquire} and the {@code submit} drains the pool, and after 64 subscribes every
     * refusal fails open forever. Every other test here builds a fresh host and makes at most two
     * asks, so not one of them would notice.
     */
    @Test
    void permitsAreReturnedSoTheBoundCannotSilentlyDisableTheFeature() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;
        RefusingTestPlugin.reason = "nope";

        for (int i = 0; i < 200; i++) {
            assertEquals(Optional.of("nope"), ask(scope("../etc")), "ask " + i + " lost its permit");
        }
    }

    /**
     * <strong>An exhausted pool serves the subscription — and the permit is released by the TASK.</strong>
     *
     * <p>This replaces a test that could not fail. That one abandoned one ask and then made a hundred
     * more SEQUENTIALLY: with 64 permits and at most one outstanding, 63 stayed free and absorbed the
     * leak it claimed to detect. It also passed under the mutation its own javadoc named.
     *
     * <p>Two things have to be true at once for this one to pass, and they are the two the design
     * rests on:
     *
     * <ul>
     *   <li>the permit belongs to the TASK, not to the waiter — so 64 asks abandoned by the deadline
     *       are still holding theirs, and the 65th is not asked at all. Move the release into the
     *       waiter's {@code finally} and each timed-out ask hands its permit straight back, so the
     *       65th IS asked and returns a refusal, and this fails;</li>
     *   <li>not asking is fail-OPEN — the 65th is served, which is the branch the class javadoc
     *       claims is asserted and, until now, nothing executed.</li>
     * </ul>
     *
     * <p>{@link RefusingTestPlugin.Answer#WEDGE} rather than {@code HANG} because the host cancels
     * with an interrupt: a merely-blocked plugin returns its permit the instant it is abandoned, so a
     * pool bounded against leaked work could never be seen to fill. The real case does not interrupt.
     *
     * <p><strong>It costs ~8 seconds, and lowering the deadline would not help.</strong> Measured, an
     * abandoned ask costs its deadline plus a fixed ~0.1s, so at 20ms the fixed part is already 5/6 of
     * it and at 5ms it would be 24/25 — the floor is the pool size times that constant. Filling the
     * pool is what the test is for, so the cost is the feature's, not the test's.
     */
    @Test
    void anExhaustedPoolServesTheSubscriptionAndReleasesWithTheTask() {
        startRefusingSource();
        host.setScopeRefusalTimeout(Duration.ofMillis(20));
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.WEDGE;
        for (int i = 0; i < MAX_ASKS; i++) {
            assertEquals(Optional.empty(), ask(scope("../etc")), "wedged ask " + i + " answered");
        }

        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;
        RefusingTestPlugin.reason = "nope";
        final int askedBefore = RefusingTestPlugin.ASKED.get();
        assertEquals(Optional.empty(), ask(scope("../etc")),
                "every permit is held by work that outlived its deadline, so this one is not asked");
        assertEquals(askedBefore, RefusingTestPlugin.ASKED.get(),
                "...and 'not asked' means the plugin never saw it, not that it answered empty");

        RefusingTestPlugin.released.countDown();
        assertTrue(awaitRefusalAgain(), "permits never came back once the wedged work finished");
    }

    /** Poll until an ask is answered again, or give up — the wedged tasks finish on their own threads. */
    private boolean awaitRefusalAgain() {
        final long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (ask(scope("../etc")).isPresent()) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    /**
     * A source that is REGISTERED but has no live instance is not asked.
     *
     * <p>The branch ADR ruling 2 is mostly about — a restart, or a source whose config would not let
     * it start, which this slice makes likelier because an unconfigured root is now a source that does
     * not come up. Reached by holding {@code start()}: {@code startSource} puts the controller in
     * {@code sources} BEFORE it calls {@code begin}, so in that window the source is routable and its
     * instance is null.
     *
     * <p>Deliberately not {@code stopSource}, which an earlier version of this test used: that removes
     * the controller from {@code sources} first, so it exercises the no-SOURCE branch one step earlier
     * and leaves this guard untouched — the test would have passed with {@code currentPlugin()}
     * replaced by anything at all.
     */
    @Test
    void aRegisteredSourceWithNoLiveInstanceIsNotAsked() throws Exception {
        RefusingTestPlugin.startGate = new CountDownLatch(1);
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;
        RefusingTestPlugin.reason = "nope";
        final Thread starter = new Thread(this::startRefusingSource, "start-refusing-source");
        starter.start();
        assertTrue(RefusingTestPlugin.starting.await(10, TimeUnit.SECONDS), "start() never entered");

        assertEquals(Optional.empty(), ask(scope("../etc")),
                "registered, routable, and no instance — so no answer, and the subscription is served");
        assertEquals(0, RefusingTestPlugin.ASKED.get(), "nothing was asked");

        RefusingTestPlugin.startGate.countDown();
        starter.join(10_000);
        assertTrue(awaitRefusalAgain(), "...and once it is live, the same scope is refused");
    }

    /**
     * A plugin returning {@code null} where the signature says {@code Optional} is contained too.
     *
     * <p>It belongs beside the throwing case and is NOT the same case: every other misbehaviour here
     * arrives as an exception, and this one arrives as a value. Unguarded it is an NPE on a client's
     * SUBSCRIBE thread, under the session's lifecycle lock, past every containment this seam has —
     * the one way of getting no answer that would not have served the subscription.
     */
    @Test
    void aNullAnswerIsContainedAndTheSubscriptionIsServed() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.NULL;

        assertEquals(Optional.empty(), ask(scope("../etc")));
        assertEquals(1, RefusingTestPlugin.ASKED.get(), "the plugin WAS asked; its answer was null");
    }

    /** A blank reason is a plugin that did not answer, not a refusal with nothing to say. */
    @Test
    void aBlankReasonIsNotARefusal() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;
        RefusingTestPlugin.reason = "   ";

        assertEquals(Optional.empty(), ask(scope("../etc")),
                "rendering it would put `rejected:  (code 7)` in front of a user");
    }

    /** A table this host serves from no source at all is nobody's to refuse. */
    @Test
    void aTableNoSourceServesIsNotRefused() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;

        assertEquals(Optional.empty(),
                ask(new TableScope("somewhere-else", FieldMap.builder().put("dir", "x").build())),
                "the distributed case, where the plugin runs in another process entirely");
        assertEquals(0, RefusingTestPlugin.ASKED.get());
    }

    /** One refusal among several inputs rejects, and names the one that refused. */
    @Test
    void oneRefusalAmongSeveralScopesIsEnoughAndIsNamed() {
        startRefusingSource();
        RefusingTestPlugin.answer = RefusingTestPlugin.Answer.REFUSE;
        RefusingTestPlugin.reason = "nope";

        final DefaultPluginHost.ScopeRefusal refusal = host.refuseScopes(
                List.of(new TableScope("unserved", FieldMap.builder().put("dir", "x").build()),
                        scope("../etc"))).orElseThrow();

        assertEquals(TABLE, refusal.tableId());
    }

    /**
     * <strong>Ruling 1, asserted where it is observable at all.</strong>
     *
     * <p>A plugin that does not override {@code refuseScope} inherits a default that answers "nothing
     * to say" — which is byte-for-byte the answer the host produces when it does not ask. So there is
     * no behavioural probe for "was it asked": the rule IS the detection, and the detection is what is
     * tested. {@link ScopedTestPlugin} and {@link RefusingTestPlugin} differ in exactly this one
     * respect, which is the difference the host looks for.
     *
     * <p>The two things deliberately NOT copied from {@code refuseUnwidenedPlugin} are pinned here
     * too: the check is not gated on {@code Capability.SUBSCRIBE} — {@code RefusingTestPlugin}
     * declares {@code SNAPSHOT} alone, exactly as {@code FilesystemPlugin} does, and gating it would
     * have silently disabled the feature for its only real implementer — and a class with no such
     * method is "never ask" rather than an exception.
     */
    @Test
    void onlyAPluginThatOverridesTheMethodIsEverAsked() {
        assertTrue(DefaultPluginHost.overridesRefuseScope(discovered(RefusingTestPlugin.class,
                        Set.of(Capability.SNAPSHOT))),
                "an overriding plugin is asked — and is not skipped for lacking SUBSCRIBE");
        assertFalse(DefaultPluginHost.overridesRefuseScope(discovered(ScopedTestPlugin.class,
                        Set.of(Capability.SUBSCRIBE))),
                "a plugin on the inherited default is never asked");
    }

    private static DiscoveredPlugin discovered(final Class<? extends com.soliscode.webui.datasource.spi.Plugin> type,
            final Set<Capability> caps) {
        return new DiscoveredPlugin(new PluginDescriptor("test.x", Version.of(1, 0, 0),
                Version.of(0, 4, 0), caps), type);
    }
}
