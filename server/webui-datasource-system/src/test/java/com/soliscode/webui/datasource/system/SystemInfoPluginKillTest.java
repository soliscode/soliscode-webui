/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.system;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The kill/force-kill commands (#155). Every case here is a REFUSAL except the last two, because the
 * refusals are the feature: a bulk kill over a mixed selection makes partial refusal the normal
 * outcome, and each refusal has to be distinguishable by the caller.
 */
class SystemInfoPluginKillTest {

    private static final long START_MS = 50_000_000L;
    /** The wire carries a timestamp as epoch MICROS; the sample holds millis. */
    private static final long START_MICROS = START_MS * 1000;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final AtomicInteger nanos = new AtomicInteger();

    @Test
    @DisplayName("the descriptor advertises COMMAND, or the host never routes a kill here")
    void advertisesCommand() {
        // A capability the plugin implements and does not declare is a command that is refused before
        // it ever reaches `execute` — the failure is at the host, far from the code that looks right.
        assertTrue(plugin(sampler()).descriptor().capabilities().contains(Capability.COMMAND));
    }

    @Test
    @DisplayName("refuses to kill the server process")
    void refusesSelf() {
        final long self = ProcessHandle.current().pid();
        final CapturingCallback cb = new CapturingCallback();
        // Scripted as a live, own-user process, so ONLY the self-check can refuse it.
        plugin(sampler(realProcess(self, currentUser())))
                .execute(kill(self, realStartMs(self) * 1000), cb);
        assertEquals("REFUSED", cb.rejectCode);
        assertTrue(cb.rejectMessage.contains("server"), cb.rejectMessage);
    }

    @Test
    @DisplayName("refuses a pid that is no longer running")
    void refusesGone() {
        final CapturingCallback cb = new CapturingCallback();
        plugin(sampler()).execute(kill(4242, START_MICROS), cb);
        assertEquals("GONE", cb.rejectCode);
    }

    @Test
    @DisplayName("refuses when the pid has been REUSED — the identity check, not the pid check")
    void refusesRecycledPid() {
        // The whole reason `startedAt` exists. The user selects pid 4242, it exits, and the OS hands
        // 4242 to another process owned by the same user before the click lands. Both the self-check
        // and the owner-check pass on the new process; only the start time differs.
        final CapturingCallback cb = new CapturingCallback();
        plugin(sampler(new ProcessSample(4242, "the-new-one", currentUser(), "RUNNING",
                0, 0, 0, 0, 1, START_MS + 5_000, "", "", "", 0, 0, 0, -1)))
                .execute(kill(4242, START_MICROS), cb);
        assertEquals("GONE", cb.rejectCode);
        assertTrue(cb.rejectMessage.contains("reused"), cb.rejectMessage);
    }

    @Test
    @DisplayName("refuses a process owned by someone else — asked of ProcessHandle, not of the sample")
    void refusesOtherUser() throws Exception {
        assumeTrue(!isWindows(), "POSIX ownership");
        // pid 1 (init/launchd) is owned by root and this suite is not. The SAMPLE claims our own user,
        // so the only thing that can refuse is the real ownership check — which is the point: a guard
        // that trusted the sample would be trusting the same source that told us the process exists.
        assumeTrue(ProcessHandle.of(1).isPresent(), "pid 1 must be visible");
        assumeTrue(!currentUser().equals(ProcessHandle.of(1).get().info().user().orElse("")),
                "this suite must not be running as the owner of pid 1");
        final CapturingCallback cb = new CapturingCallback();
        plugin(sampler(realProcess(1, currentUser()))).execute(kill(1, realStartMs(1) * 1000), cb);
        assertEquals("REFUSED", cb.rejectCode);
        assertTrue(cb.rejectMessage.contains("not to you"), cb.rejectMessage);
    }

    @Test
    @DisplayName("refuses once the source has STOPPED — a shut-down source must not act")
    void refusesAfterStop() throws Exception {
        assumeTrue(!isWindows(), "POSIX signal semantics");
        final Process victim = new ProcessBuilder("sleep", "30").start();
        try {
            final SystemInfoPlugin plugin =
                    plugin(sampler(realProcess(victim.pid(), currentUser())));
            plugin.stop();
            final CapturingCallback cb = new CapturingCallback();
            plugin.execute(kill(victim.pid(), realStartMs(victim.pid()) * 1000), cb);
            assertEquals("UNAVAILABLE", cb.rejectCode);
            // And it really did not act: closing the subscriptions is not the same as disarming the
            // command path, and the process is the only witness that can tell those apart.
            assertFalse(victim.waitFor(2, TimeUnit.SECONDS), "a stopped source must not signal");
        } finally {
            reap(victim);
        }
    }

    @Test
    @DisplayName("fails closed without the start time — a pid-only kill is the defect it prevents")
    void refusesMissingStartedAt() {
        // Accepting "just this once" would make the identity guard optional, and an optional guard is
        // one the next caller omits.
        final CapturingCallback cb = new CapturingCallback();
        plugin(sampler(process(4242, currentUser()))).execute(
                new CommandRequest(SystemInfoPlugin.KILL_COMMAND_ID, UUID.randomUUID(),
                        FieldMap.builder().int64(SystemInfoPlugin.PARAM_PID, 4242).build(),
                        Map.of(), TIMEOUT),
                cb);
        assertEquals("INVALID_PARAMS", cb.rejectCode);
        assertEquals(SystemInfoPlugin.PARAM_STARTED_AT, cb.fieldErrors.get(0).field());
    }

    @Test
    @DisplayName("fails closed without the pid — the parameter that names the process")
    void refusesMissingPid() {
        final CapturingCallback cb = new CapturingCallback();
        plugin(sampler(process(4242, currentUser()))).execute(
                new CommandRequest(SystemInfoPlugin.KILL_COMMAND_ID, UUID.randomUUID(),
                        FieldMap.builder().int64(SystemInfoPlugin.PARAM_STARTED_AT, START_MICROS).build(),
                        Map.of(), TIMEOUT),
                cb);
        assertEquals("INVALID_PARAMS", cb.rejectCode);
        assertEquals("a process id is required", cb.rejectMessage);
        assertEquals(SystemInfoPlugin.PARAM_PID, cb.fieldErrors.get(0).field());
        assertEquals("missing", cb.fieldErrors.get(0).message());
    }

    @Test
    @DisplayName("refuses a sampled pid the OS has no process for — gone between the sweep and the handle")
    void refusesASampledPidWithNoHandle() {
        // No OS allows a pid this high (Linux caps pid_max at 2^22, macOS at 99999), so the sample is
        // live, its start time matches, and only the handle lookup can refuse it.
        final long noSuchPid = Integer.MAX_VALUE - 1L;
        assumeTrue(ProcessHandle.of(noSuchPid).isEmpty(), "this host has a process at the test's pid");
        final CapturingCallback cb = new CapturingCallback();
        plugin(sampler(process(noSuchPid, currentUser()))).execute(kill(noSuchPid, START_MICROS), cb);
        assertEquals("GONE", cb.rejectCode);
        assertEquals("process " + noSuchPid + " is no longer running", cb.rejectMessage);
    }

    @Test
    @DisplayName("an owner refusal names the other owner, or says it cannot establish one")
    void anOwnerRefusalSaysWhy() {
        final Optional<String> alice = Optional.of("alice");
        final Optional<String> bob = Optional.of("bob");
        assertEquals("process 7 belongs to alice, not to you", SystemInfoPlugin.ownerRefusal(7, alice, bob));
        final String unknown = "cannot establish the owner of process 7; refusing";
        assertEquals(unknown, SystemInfoPlugin.ownerRefusal(7, Optional.empty(), bob));
        assertEquals(unknown, SystemInfoPlugin.ownerRefusal(7, alice, Optional.empty()));
        assertEquals(unknown, SystemInfoPlugin.ownerRefusal(7, Optional.empty(), Optional.empty()));
    }

    @Test
    @DisplayName("refuses a command this source does not service")
    void refusesUnknownCommand() {
        final CapturingCallback cb = new CapturingCallback();
        plugin(sampler()).execute(new CommandRequest("cmd.somethingElse", UUID.randomUUID(),
                FieldMap.builder().int64(SystemInfoPlugin.PARAM_PID, 1).build(), Map.of(), TIMEOUT), cb);
        assertEquals("UNKNOWN_COMMAND", cb.rejectCode);
    }

    @Test
    @DisplayName("refuses before the source is started, rather than throwing")
    void refusesBeforeStart() {
        // `execute` reads the sampler from a different thread than `start()` writes it. Unstarted, the
        // source must not act at all — the same answer as after `stop()`, and a stronger one than
        // "nothing is known to be alive".
        final SystemInfoPlugin plugin = new SystemInfoPlugin(SystemInfoPluginKillTest::unusedSampler,
                nanos::get, () -> 0L);
        plugin.init(new SimplePluginContext("test", Map.of(), new InertScheduler()));
        final CapturingCallback cb = new CapturingCallback();
        plugin.execute(kill(4242, START_MICROS), cb);
        assertEquals("UNAVAILABLE", cb.rejectCode);
    }

    @Test
    @DisplayName("kills a real process it is allowed to kill, and says which signal it sent")
    void killsForReal() throws Exception {
        assumeTrue(!System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
                .contains("win"), "POSIX signal semantics");
        final Process victim = new ProcessBuilder("sleep", "30").start();
        try {
            final long pid = victim.pid();
            final CapturingCallback cb = new CapturingCallback();
            plugin(sampler(realProcess(pid, currentUser())))
                    .execute(kill(pid, realStartMs(pid) * 1000), cb);

            assertNull(cb.rejectCode, "expected no refusal, got " + cb.rejectCode);
            assertNotNull(cb.result);
            assertEquals("SIGTERM", cb.result.getString("signal"));
            // The assertion that matters: the process is actually gone. A result payload proves the
            // code path ran, not that anything died.
            assertTrue(victim.waitFor(10, TimeUnit.SECONDS), "the victim should have exited");
            assertFalse(victim.isAlive());
        } finally {
            victim.destroyForcibly();
        }
    }

    @Test
    @DisplayName("force kill really sends SIGKILL — proven on a process that IGNORES SIGTERM")
    void forceKillSendsSigkill() throws Exception {
        assumeTrue(!isWindows(), "POSIX signal semantics");
        // Asserting the reported signal STRING proves the label, not the behaviour: swapping
        // `destroyForcibly()` for `destroy()` still reports SIGKILL and still kills an ordinary
        // process. The only witness that separates the two is a process SIGTERM cannot kill.
        final Process victim = ignoresSigterm();
        try {
            final long pid = victim.pid();
            final CapturingCallback cb = new CapturingCallback();
            plugin(sampler(realProcess(pid, currentUser()))).execute(
                    new CommandRequest(SystemInfoPlugin.FORCE_KILL_COMMAND_ID, UUID.randomUUID(),
                            params(pid, realStartMs(pid) * 1000), Map.of(), TIMEOUT),
                    cb);
            assertNull(cb.rejectCode, "expected no refusal, got " + cb.rejectCode);
            assertEquals("SIGKILL", cb.result.getString("signal"));
            assertTrue(victim.waitFor(10, TimeUnit.SECONDS), "SIGKILL should have killed it");
        } finally {
            reap(victim);
        }
    }

    @Test
    @DisplayName("plain kill sends SIGTERM, which a process may ignore — the other half of the pair")
    void plainKillSendsSigtermAndCanBeIgnored() throws Exception {
        assumeTrue(!isWindows(), "POSIX signal semantics");
        // The companion witness. Without it, `destroyForcibly()` everywhere would pass the test above
        // and silently make "Kill" unsurvivable — the opposite defect, equally invisible.
        final Process victim = ignoresSigterm();
        try {
            final long pid = victim.pid();
            final CapturingCallback cb = new CapturingCallback();
            plugin(sampler(realProcess(pid, currentUser())))
                    .execute(kill(pid, realStartMs(pid) * 1000), cb);
            assertNull(cb.rejectCode, "expected no refusal, got " + cb.rejectCode);
            assertEquals("SIGTERM", cb.result.getString("signal"));
            assertFalse(victim.waitFor(2, TimeUnit.SECONDS),
                    "SIGTERM was ignored, so the process must still be alive");
        } finally {
            reap(victim);
        }
    }

    @Test
    @DisplayName("ownership FAILS CLOSED when either side is unknown")
    void ownershipFailsClosed() {
        // The branch no test on a developer's machine can reach through `execute`:
        // `ProcessHandle.info().user()` is always present there, so an unknown owner cannot be
        // produced end to end. It is also the branch most likely to matter in a hardened deployment.
        assertTrue(SystemInfoPlugin.ownedByMe(Optional.of("me"), Optional.of("me")));
        assertFalse(SystemInfoPlugin.ownedByMe(Optional.of("you"), Optional.of("me")));
        assertFalse(SystemInfoPlugin.ownedByMe(Optional.empty(), Optional.of("me")));
        assertFalse(SystemInfoPlugin.ownedByMe(Optional.of("me"), Optional.empty()));
        assertFalse(SystemInfoPlugin.ownedByMe(Optional.empty(), Optional.empty()));
    }

    @Test
    @DisplayName("OSHI and the JDK agree on a process's start time — the tolerance's premise")
    void oshiAndJdkAgreeOnStartTime() throws Exception {
        assumeTrue(!isWindows(), "POSIX process metadata");
        // The command cross-checks its OSHI sample against the JDK handle it is about to signal, with
        // a tolerance, because the two round the same kernel field differently. That tolerance is an
        // ASSUMPTION about this platform, and an assumption nothing tests is how a guard comes to
        // refuse every kill on some other one. Here it is, measured.
        final Process victim = new ProcessBuilder("sleep", "30").start();
        try {
            final long jdkMs = realStartMs(victim.pid());
            final ProcessSample oshi = new OshiSystemSampler().processes(true).stream()
                    .filter(p -> p.pid() == victim.pid())
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("OSHI did not see the spawned process"));
            assertTrue(Math.abs(oshi.startTimeMs() - jdkMs) <= SystemInfoPlugin.START_TIME_TOLERANCE_MS,
                    "OSHI " + oshi.startTimeMs() + " vs JDK " + jdkMs + " — if this fails, the "
                            + "cross-API tolerance in SystemInfoPlugin is wrong for this platform. "
                            + "It is a rounding allowance, and widening it widens a real exposure.");
        } finally {
            reap(victim);
        }
    }

    @Test
    @DisplayName("refuses when the SAMPLE and the HANDLE describe different processes")
    void refusesWhenSampleAndHandleDisagree() throws Exception {
        assumeTrue(!isWindows(), "POSIX process metadata");
        // The window between the sweep and `ProcessHandle.of`: the pid is reused by another process
        // of this same user, so identity-against-the-sample and ownership both pass, and only the
        // sample-to-handle pairing can catch it. Simulated by giving the sampler a real, live pid with
        // a start time that is not that process's — which is precisely what a stale sample IS.
        final Process victim = new ProcessBuilder("sleep", "30").start();
        try {
            final CapturingCallback cb = new CapturingCallback();
            // JUST outside the tolerance, not wildly outside: the bound is the thing under test, and a
            // fabricated 1970 timestamp would pass against almost any bound.
            final long justOutside = realStartMs(victim.pid()) - SystemInfoPlugin.START_TIME_TOLERANCE_MS - 1;
            plugin(sampler(new ProcessSample(victim.pid(), "proc", currentUser(), "RUNNING",
                    0, 0, 0, 0, 1, justOutside, "", "", "", 0, 0, 0, -1)))
                    .execute(kill(victim.pid(), justOutside * 1000), cb);
            assertEquals("GONE", cb.rejectCode);
            assertTrue(cb.rejectMessage.contains("changed identity"), cb.rejectMessage);
            assertFalse(victim.waitFor(1, TimeUnit.SECONDS), "it must not have been signalled");
        } finally {
            reap(victim);
        }
    }

    @Test
    @DisplayName("stop() waits for a kill in flight — 'once stop returns, nothing acts'")
    void stopWaitsForAKillInFlight() throws Exception {
        assumeTrue(!isWindows(), "POSIX signal semantics");
        // The DOWN check alone only orders SEQUENTIAL calls. The guarantee worth having is that a kill
        // already inside `execute` cannot signal after `stop()` has returned, and that needs the two to
        // share a critical section. Pinned by ORDER, with the sampler held open on a latch — no sleeps,
        // and the assertion cannot pass for the wrong reason: `stop` is only released by the kill.
        final Process victim = new ProcessBuilder("sleep", "30").start();
        final CountDownLatch inSampler = new CountDownLatch(1);
        final CountDownLatch releaseSampler = new CountDownLatch(1);
        // Not an ordering LIST. The first version recorded "kill" and "stop" from each thread after its
        // call returned — outside the monitor whose ordering it was asserting — so the killer being
        // descheduled between `execute` returning and its own `add` produced `[stop, kill]` while the
        // property held perfectly. A false negative about a true property, which is the kind that gets
        // explained away as flaky CI until the assertion stops being read (#228).
        final AtomicBoolean killDoneWhenStopReturned = new AtomicBoolean();
        try {
            final ProcessSample sample = realProcess(victim.pid(), currentUser());
            final SystemInfoPlugin plugin = plugin(new SystemSampler() {
                @Override
                public List<ThreadSample> threads(final long pid) {
                return List.of();
            }

            @Override
            public List<ProcessSample> processes(final boolean includeIdentifying) {
                    inSampler.countDown();
                    try {
                        releaseSampler.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return List.of(sample);
                }

                @Override
                public List<CpuSample> cpu() {
                    return List.of();
                }

                @Override
                public List<MemorySample> memory() {
                    return List.of();
                }
            });

            final CapturingCallback killOutcome = new CapturingCallback();
            final Thread killer = new Thread(() ->
                    plugin.execute(kill(victim.pid(), realStartMs(victim.pid()) * 1000), killOutcome));
            killer.start();
            assertTrue(inSampler.await(10, TimeUnit.SECONDS), "the kill should have reached the sampler");

            final Thread stopper = new Thread(() -> {
                plugin.stop();
                // Read the INSTANT `stop()` returns, from the thread that called it — this is the whole
                // observation, and the reason it replaced a pair of post-hoc `order.add` calls.
                //
                // The callback is completed inside `execute`'s `killLock` section (its `result` is the
                // last statement in that block), and `stop()` acquires the same monitor. So the JMM
                // gives: the kill's write happens-before `stop`'s monitor entry happens-before this
                // read. If `stop()` had returned mid-kill, this reads false — and it reads false for
                // that reason alone, never because a thread was slow to be scheduled.
                killDoneWhenStopReturned.set(killOutcome.completed());
            });
            stopper.start();
            // Wait until `stop` is genuinely contending for the lock, so what is observed below is a
            // real interleaving rather than a coincidence of scheduling.
            // BOUNDED. Spinning until BLOCKED hangs forever when the lock is removed — a test that
            // hangs instead of failing is worse than no test. If `stop()` never contends it has
            // already returned, which is the very failure the assertion below reports.
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (stopper.getState() != Thread.State.BLOCKED
                    && stopper.getState() != Thread.State.TERMINATED
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            // WHY the spin ended, captured before anything is released. Falling out on the DEADLINE —
            // the stopper never scheduled, still NEW or RUNNABLE — is the vacuity case (MR review): the
            // release below would then let the kill finish first, `stop()` would acquire an uncontended
            // monitor, and the observation would read true having witnessed "the kill completed before
            // the read" rather than "stop waited". Asserted, not tolerated.
            final Thread.State contendedAs = stopper.getState();
            releaseSampler.countDown();
            killer.join(10_000);
            stopper.join(10_000);

            assertTrue(contendedAs == Thread.State.BLOCKED || contendedAs == Thread.State.TERMINATED,
                    "the stopper never contended for killLock within 5s (was " + contendedAs
                            + "), so the observation below witnesses nothing");
            assertTrue(killDoneWhenStopReturned.get(), "stop() must not return mid-kill");
            // ...and it was a REAL kill that it waited for. Without this the test passes on the other
            // interleaving too: had `stop()` won the race, `execute` would reject UNAVAILABLE at the top
            // of the same block, the callback would be "completed" just as surely, and the assertion
            // above would hold having proved nothing about waiting.
            assertNull(killOutcome.rejectCode, "the kill should have succeeded: " + killOutcome.rejectMessage);
            assertNotNull(killOutcome.result, "the kill should have produced a result");
        } finally {
            releaseSampler.countDown();
            reap(victim);
        }
    }

    @Test
    @DisplayName("the tolerance stays rounding-sized — its WIDTH is the exposure")
    void toleranceStaysNarrow() {
        // Asserted ABSOLUTELY, not relative to itself. Every other test here expresses its boundary in
        // terms of the constant, so all of them move with it and none can see it widen — and widening
        // it is precisely the regression that matters: the bound is the window in which a same-user
        // process taking over the pid between the sweep and the handle resolution is still mistaken
        // for the sampled one. An earlier 1000ms meant any process under a second old, which is a
        // state every process passes through.
        assertTrue(SystemInfoPlugin.START_TIME_TOLERANCE_MS <= 20,
                "a cross-API rounding allowance, not slack: " + SystemInfoPlugin.START_TIME_TOLERANCE_MS);
        assertTrue(SystemInfoPlugin.START_TIME_TOLERANCE_MS > 0, "zero refuses every kill that rounds");
    }

    @Test
    @DisplayName("a rounding-sized difference is ACCEPTED — the tolerance is not zero-width")
    void acceptsWithinTolerance() throws Exception {
        assumeTrue(!isWindows(), "POSIX signal semantics");
        // The other side of the boundary. A tolerance of zero would pass the refusal test above and
        // break every kill on a platform that rounds at all — the failure mode the tolerance exists
        // to prevent, and one no refusal test can see.
        final Process victim = new ProcessBuilder("sleep", "30").start();
        try {
            final long justInside =
                    realStartMs(victim.pid()) - SystemInfoPlugin.START_TIME_TOLERANCE_MS + 1;
            final CapturingCallback cb = new CapturingCallback();
            plugin(sampler(new ProcessSample(victim.pid(), "proc", currentUser(), "RUNNING",
                    0, 0, 0, 0, 1, justInside, "", "", "", 0, 0, 0, -1)))
                    .execute(kill(victim.pid(), justInside * 1000), cb);
            assertNull(cb.rejectCode, "expected no refusal, got " + cb.rejectCode);
            assertTrue(victim.waitFor(10, TimeUnit.SECONDS), "it should have been signalled");
        } finally {
            reap(victim);
        }
    }

    // ---- harness ----

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * A process that ignores SIGTERM, returned only once it demonstrably does.
     *
     * Two traps, both of which produced a test that killed it on the first SIGTERM and looked like a
     * broken assertion:
     *
     * <ul>
     * <li>the shell must stay in the FOREGROUND of its own loop — a trailing single command lets
     *     {@code sh} exec it, and exec resets ignored signals, so the trap stops applying;
     * <li>the signal must not arrive before {@code trap} has RUN. Starting a process and signalling it
     *     microseconds later races the shell's own startup, and the process dies with the trap still
     *     unexecuted. The handshake below is the fix — a blocking read, not a sleep.
     * </ul>
     */
    private static Process ignoresSigterm() throws java.io.IOException {
        final Process p = new ProcessBuilder("sh", "-c",
                "trap '' TERM; echo ready; while :; do sleep 1; done").start();
        final BufferedReader out =
                new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        final String ready = out.readLine();
        if (!"ready".equals(ready)) {
            reap(p);
            throw new AssertionError("the victim never signalled readiness: " + ready);
        }
        return p;
    }

    /** Kill the victim and anything it left behind — the backgrounded sleep outlives its shell. */
    private static void reap(final Process victim) {
        victim.descendants().forEach(ProcessHandle::destroyForcibly);
        victim.destroyForcibly();
    }

    private static String currentUser() {
        return System.getProperty("user.name", "");
    }

    private static ProcessSample process(final long pid, final String user) {
        return new ProcessSample(pid, "proc-" + pid, user, "RUNNING", 0, 0, 0, 0, 1, START_MS,
                "", "", "", 0, 0, 0, -1);
    }

    /**
     * A sample for a REAL process, carrying its real start time.
     *
     * The fabricated {@link #START_MS} is fine for a pid that does not exist, but a real-process test
     * that also fabricates the start time proves less than it appears to: the command cross-checks the
     * sample against the handle it is about to signal, so a fabricated time means the test never
     * exercises the pairing. This is the blind spot the MR review named, closed.
     */
    private static ProcessSample realProcess(final long pid, final String user) {
        return new ProcessSample(pid, "proc-" + pid, user, "RUNNING", 0, 0, 0, 0, 1,
                realStartMs(pid), "", "", "", 0, 0, 0, -1);
    }

    private static long realStartMs(final long pid) {
        return ProcessHandle.of(pid).orElseThrow().info().startInstant().orElseThrow().toEpochMilli();
    }

    private static FieldMap params(final long pid, final long startedAtMicros) {
        return FieldMap.builder()
                .int64(SystemInfoPlugin.PARAM_PID, pid)
                .int64(SystemInfoPlugin.PARAM_STARTED_AT, startedAtMicros)
                .build();
    }

    private static CommandRequest kill(final long pid, final long startedAtMicros) {
        return new CommandRequest(SystemInfoPlugin.KILL_COMMAND_ID, UUID.randomUUID(),
                params(pid, startedAtMicros), Map.of(), TIMEOUT);
    }

    private static SystemSampler unusedSampler() {
        throw new AssertionError("the sampler must not be created before start()");
    }

    /** A sampler whose process listing is exactly these samples, forever. */
    private static SystemSampler sampler(final ProcessSample... processes) {
        final List<ProcessSample> listing = List.of(processes);
        return new SystemSampler() {
            @Override
            public List<ThreadSample> threads(final long pid) {
                return List.of();
            }

            @Override
            public List<ProcessSample> processes(final boolean includeIdentifying) {
                return listing;
            }

            @Override
            public List<CpuSample> cpu() {
                return List.of();
            }

            @Override
            public List<MemorySample> memory() {
                return List.of();
            }
        };
    }

    private SystemInfoPlugin plugin(final SystemSampler sampler) {
        final SystemInfoPlugin plugin =
                new SystemInfoPlugin(() -> sampler, nanos::get, () -> 0L);
        plugin.init(new SimplePluginContext("test", Map.of(), new InertScheduler()));
        plugin.start();
        return plugin;
    }

    /** Runs nothing: these tests never sweep — the kill path reads the sampler directly. */
    private static final class InertScheduler implements Scheduler {

        private static final ScheduledHandle CANCELLED = new ScheduledHandle() {
            @Override
            public void cancel() {
                // nothing was scheduled
            }

            @Override
            public boolean isCancelled() {
                return true;
            }
        };

        @Override
        public void execute(final Runnable task) {
            task.run();
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            return CANCELLED;
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            return CANCELLED;
        }
    }

    private static final class CapturingCallback implements CommandCallback {
        private String rejectCode;
        private String rejectMessage;
        private List<FieldError> fieldErrors = new ArrayList<>();
        private FieldMap result;

        @Override
        public void ack() {
            // not asserted
        }

        @Override
        public void result(final FieldMap payload) {
            this.result = payload;
        }

        @Override
        public void reject(final String code, final String message, final List<FieldError> errors) {
            this.rejectCode = code;
            this.rejectMessage = message;
            this.fieldErrors = errors;
        }

        /**
         * Whether the command has settled either way (#228).
         *
         * <p>Used by {@code stopWaitsForAKillInFlight} to observe the lock rather than the scheduler:
         * on the path that test drives — a kill that reaches the sampler — both the success and the
         * rejections are written inside {@code execute}'s {@code killLock} section, so a reader that
         * has since passed through that same monitor, which {@code stop()} does, sees the write.
         *
         * <p>NOT a general guarantee, and the distinction is the reviewable part (MR review):
         * {@code execute} rejects UNKNOWN_COMMAND, INVALID_PARAMS and the self-kill REFUSED
         * <em>before</em> taking the monitor at all. Those writes carry no such ordering — they also
         * cannot occur once a kill is inside the sampler, which is what that test has established
         * before it reads this.
         */
        boolean completed() {
            return result != null || rejectCode != null;
        }
    }
}
