/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runtime source reconciliation (ADR-0021 / O7): add / hot-patch / restart / remove, with isolation. */
class PluginHostReconcileTest {

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
        transport.close();
    }

    private DefaultPluginHost host() {
        host = new DefaultPluginHost(PluginRegistry.of(List.of(
                new DiscoveredPlugin(new ReconfigurableTestPlugin().descriptor(), ReconfigurableTestPlugin.class),
                new DiscoveredPlugin(healthyDescriptor(), HealthyTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());
        return host;
    }

    private static PluginDescriptor healthyDescriptor() {
        return new PluginDescriptor(HealthyTestPlugin.PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE));
    }

    private static SourceDefinition rec(final String id, final Map<String, String> config, final String... tables) {
        return new SourceDefinition(id, ReconfigurableTestPlugin.PLUGIN_ID, config,
                Arrays.stream(tables).map(t -> TableSpec.of(t, List.of("k"))).toList());
    }

    private ReconfigurableTestPlugin active(final String id) {
        return (ReconfigurableTestPlugin) host.activePlugin(id).orElseThrow();
    }

    @Test
    void reconcileStartsAddedStopsRemovedAndHotPatches() {
        final DefaultPluginHost h = host();
        h.startSource(rec("s1", Map.of("rate", "1"), "table.a"));
        h.startSource(rec("s2", Map.of("rate", "1"), "table.b"));
        final ReconfigurableTestPlugin s1Before = active("s1");

        final ReconcileResult result = h.reconcile(List.of(
                rec("s1", Map.of("rate", "2"), "table.a"),   // patchable rate change → hot-patch
                rec("s3", Map.of("rate", "9"), "table.c")));  // new → start; s2 omitted → stop

        assertEquals(Set.of("s3"), result.started());
        assertEquals(Set.of("s2"), result.stopped());
        assertEquals(Set.of("s1"), result.patched());
        assertTrue(result.restarted().isEmpty());
        assertTrue(result.allSucceeded());
        // s1 was hot-patched IN PLACE — the same instance, the new value applied live.
        assertSame(s1Before, active("s1"), "patch reuses the running instance (no restart)");
        assertEquals("2", active("s1").rate());
        assertEquals(1, active("s1").reconfigureCount());
        // s2 was drained + stopped; s3 was started fresh with its config.
        assertTrue(h.activePlugin("s2").isEmpty());
        assertEquals("9", active("s3").rate());
    }

    @Test
    void nonPatchableConfigChangeRestartsTheSource() {
        final DefaultPluginHost h = host();
        h.startSource(rec("s1", Map.of("rate", "1", "mode", "a"), "table.a"));
        final ReconfigurableTestPlugin before = active("s1");

        final ReconcileResult result = h.reconcile(List.of(rec("s1", Map.of("rate", "1", "mode", "b"), "table.a")));

        assertEquals(Set.of("s1"), result.restarted());
        assertTrue(result.patched().isEmpty());
        assertNotSame(before, active("s1"), "a non-patchable key change restarts (fresh instance)");
        assertEquals(0, active("s1").reconfigureCount());
    }

    @Test
    void tableChangeRestartsTheSource() {
        final DefaultPluginHost h = host();
        h.startSource(rec("s1", Map.of("rate", "1"), "table.a"));
        final ReconfigurableTestPlugin before = active("s1");

        final ReconcileResult result = h.reconcile(List.of(rec("s1", Map.of("rate", "1"), "table.a", "table.b")));

        assertEquals(Set.of("s1"), result.restarted());
        assertNotSame(before, active("s1"));
    }

    @Test
    void throttleChangeRestartsTheSource() {
        final DefaultPluginHost h = host();
        final List<TableSpec> tables = List.of(TableSpec.of("table.a", List.of("k")));
        h.startSource(new SourceDefinition("s1", ReconfigurableTestPlugin.PLUGIN_ID, Map.of("rate", "1"),
                tables, ThrottleConfig.perKey(10, true)));
        final ReconfigurableTestPlugin before = active("s1");

        final ReconcileResult result = h.reconcile(List.of(new SourceDefinition("s1",
                ReconfigurableTestPlugin.PLUGIN_ID, Map.of("rate", "1"), tables, ThrottleConfig.perKey(20, true))));

        assertEquals(Set.of("s1"), result.restarted());
        assertNotSame(before, active("s1"));
    }

    @Test
    void configChangeOnAPluginWithNoPatchableKeysRestarts() {
        final DefaultPluginHost h = host();
        final List<TableSpec> tables = List.of(TableSpec.of("t", List.of("k")));
        h.startSource(new SourceDefinition("h1", HealthyTestPlugin.PLUGIN_ID, Map.of("x", "1"), tables));

        final ReconcileResult result = h.reconcile(List.of(
                new SourceDefinition("h1", HealthyTestPlugin.PLUGIN_ID, Map.of("x", "2"), tables)));

        assertEquals(Set.of("h1"), result.restarted(), "no patchable keys ⇒ any config change restarts");
    }

    @Test
    void aFailedActionIsContainedAndPeersUndisturbed() {
        final DefaultPluginHost h = host();
        h.startSource(rec("s1", Map.of("rate", "1"), "table.a"));
        h.startSource(rec("s2", Map.of("rate", "1"), "table.b"));
        final ReconfigurableTestPlugin s2Before = active("s2");
        // s3 references an unknown plugin, so its start fails; s1 patches; s2 is unchanged.
        final SourceDefinition badS3 = new SourceDefinition("s3", "missing.plugin", Map.of(),
                List.of(TableSpec.of("table.c", List.of("k"))));

        final ReconcileResult result = h.reconcile(List.of(rec("s1", Map.of("rate", "2"), "table.a"),
                rec("s2", Map.of("rate", "1"), "table.b"), badS3));

        assertFalse(result.allSucceeded());
        assertTrue(result.failed().containsKey("s3"));
        assertEquals(Set.of("s1"), result.patched());
        // The failure was contained: the untouched peer s2 keeps its instance and stays running.
        assertSame(s2Before, active("s2"));
        assertTrue(h.activePlugin("s2").isPresent());
    }

    @Test
    void aFailedHotPatchRetainsOldConfigAndRetriesOnNextReconcile() {
        final DefaultPluginHost h = host();
        h.startSource(rec("s1", Map.of("rate", "1"), "table.a"));
        final ReconfigurableTestPlugin before = active("s1");

        // Patch to a value whose live reconfigure() throws: the source is recorded FAILED, not patched, and
        // is not restarted — the old config stays in force (host contains the plugin exception).
        final ReconcileResult failed = h.reconcile(
                List.of(rec("s1", Map.of("rate", ReconfigurableTestPlugin.EXPLODE), "table.a")));
        assertTrue(failed.failed().containsKey("s1"));
        assertTrue(failed.patched().isEmpty());
        assertSame(before, active("s1"), "a failed hot-patch does not restart the source");
        assertEquals("1", before.rate(), "the old config stays in force after a failed patch");

        // The stored definition was rolled back to the old config, so re-asserting the ORIGINAL config is a
        // pure no-op (not a phantom re-patch) — proving the failed patch did not leave the definition stuck
        // at the failed value (which would otherwise be swallowed as a no-op by sameSource).
        final ReconcileResult reNoop = h.reconcile(List.of(rec("s1", Map.of("rate", "1"), "table.a")));
        assertTrue(reNoop.patched().isEmpty() && reNoop.failed().isEmpty() && reNoop.restarted().isEmpty(),
                "definition rolled back ⇒ the original config reconciles as a no-op");
        // And a subsequent good patch still applies live to the same instance.
        final ReconcileResult ok = h.reconcile(List.of(rec("s1", Map.of("rate", "3"), "table.a")));
        assertEquals(Set.of("s1"), ok.patched());
        assertSame(before, active("s1"));
        assertEquals("3", active("s1").rate());
    }

    @Test
    void reconcileNoOpWhenUnchangedThenEmptyStopsAll() {
        final DefaultPluginHost h = host();
        h.startSource(rec("s1", Map.of("rate", "1"), "table.a"));

        final ReconcileResult noop = h.reconcile(List.of(rec("s1", Map.of("rate", "1"), "table.a")));
        assertTrue(noop.started().isEmpty() && noop.stopped().isEmpty()
                && noop.patched().isEmpty() && noop.restarted().isEmpty(), "an identical def is a no-op");

        final ReconcileResult drain = h.reconcile(List.of());
        assertEquals(Set.of("s1"), drain.stopped());
        assertTrue(h.status().isEmpty());
    }

    @Test
    void aHungHotPatchDoesNotCommitAStaleValueAndResyncsOnReturn() throws Exception {
        final DefaultPluginHost h = host();
        h.setReconcileActionTimeout(Duration.ofMillis(200));
        h.startSource(rec("s1", Map.of("rate", "A"), "table.a"));
        final ReconfigurableTestPlugin inst = active("s1");

        // Patch to WEDGE: the live reconfigure() blocks past the deadline → timed out + abandoned (the patch
        // is NOT committed; the definition never advances past A).
        final String wedge = ReconfigurableTestPlugin.WEDGE;
        ReconfigurableTestPlugin.armWedge();
        final ReconcileResult wedged = h.reconcile(List.of(rec("s1", Map.of("rate", wedge), "table.a")));
        assertTrue(wedged.failed().containsKey("s1"));
        assertTrue(wedged.patched().isEmpty());

        // Newer metadata resets to A while the patch is wedged: a no-op, because the abandoned patch left the
        // definition at A — the stale WEDGE target does not linger and win later.
        final ReconcileResult reset = h.reconcile(List.of(rec("s1", Map.of("rate", "A"), "table.a")));
        assertTrue(reset.patched().isEmpty() && reset.failed().isEmpty(),
                "the abandoned patch left the definition at A ⇒ resetting to A is a no-op");

        // Release the wedged patch: on return it is superseded, so it must NOT commit WEDGE — it re-syncs the
        // live instance back to the committed A (reconfigure runs twice on the instance: WEDGE then A).
        ReconfigurableTestPlugin.releaseWedge();
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline && inst.reconfigureCount() < 2) {
            Thread.onSpinWait();
        }
        assertEquals("A", inst.rate(), "a superseded hung patch re-syncs the live instance to the committed config");
        assertSame(inst, active("s1"), "the source was hot-patched throughout — never restarted");

        // A fresh reconcile to A is still a no-op ⇒ the definition was never advanced to the stale WEDGE.
        final ReconcileResult after = h.reconcile(List.of(rec("s1", Map.of("rate", "A"), "table.a")));
        assertTrue(after.patched().isEmpty() && after.failed().isEmpty());
    }

    @Test
    void aHungStartIsAbandonedAndTearsDownWhenItReturns() throws Exception {
        BlockingStartTestPlugin.reset();
        host = new DefaultPluginHost(PluginRegistry.of(List.of(
                new DiscoveredPlugin(BlockingStartTestPlugin.descriptorOf(), BlockingStartTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());
        host.setReconcileActionTimeout(Duration.ofMillis(200));

        final SourceDefinition def = new SourceDefinition("b1", BlockingStartTestPlugin.PLUGIN_ID, Map.of(),
                List.of(TableSpec.of("t", List.of("k"))));
        final ReconcileResult result = host.reconcile(List.of(def));

        // The start wedged past the deadline: reported failed (not started), but its placeholder is still
        // registered (it registered before the plugin's start() blocked) and is NOT in service.
        assertTrue(result.failed().containsKey("b1"), "a start blocked past the deadline is reported failed");
        assertTrue(result.started().isEmpty());
        BlockingStartTestPlugin.awaitEntered();
        assertFalse(host.status().isEmpty(), "a hung start leaves an isolated, non-activating placeholder");

        // Release the wedged start: on return it must tear down + unregister for the abandoned generation so
        // the source self-heals (busy-spin, not a timed sleep — the teardown lands within milliseconds).
        BlockingStartTestPlugin.release();
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline && !host.status().isEmpty()) {
            Thread.onSpinWait();
        }
        assertTrue(host.status().isEmpty(), "the abandoned start unregistered itself on return (self-heal)");
    }

    @Test
    void duplicateDesiredIdRejected() {
        final DefaultPluginHost h = host();
        assertThrows(IllegalArgumentException.class, () -> h.reconcile(List.of(
                rec("s1", Map.of(), "table.a"), rec("s1", Map.of(), "table.b"))));
    }
}
