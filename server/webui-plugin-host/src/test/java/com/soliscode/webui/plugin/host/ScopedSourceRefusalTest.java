/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A source whose tables declare params its plugin does not support refuses to start (ADR-0035 §2).
 *
 * <p>The widened {@code subscribe} defaults to delegating to the unscoped form, which is correct
 * exactly where it is honest — for a table declaring no params — and silently wrong for one that
 * does: the plugin would serve the whole table and nobody would be told. That silence is the defect
 * this refusal exists to prevent, and it is the reason the check lives at start rather than at the
 * first subscription.
 */
final class ScopedSourceRefusalTest {

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
        transport.close();
    }

    private DefaultPluginHost hostFor(final PluginDescriptor descriptor) {
        return hostFor(descriptor, HealthyTestPlugin.class);
    }

    private DefaultPluginHost hostFor(final PluginDescriptor descriptor,
            final Class<? extends Plugin> pluginClass) {
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, pluginClass))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());
        return host;
    }

    private static PluginDescriptor descriptor(final Set<String> supportedParams) {
        return descriptor(supportedParams, Set.of());
    }

    private static PluginDescriptor descriptor(final Set<String> supportedParams,
            final Set<String> entitlementParams) {
        return new PluginDescriptor(HealthyTestPlugin.PLUGIN_ID, Version.of(1, 0, 0),
                Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE), Set.of(), null, supportedParams,
                entitlementParams);
    }

    private static SourceDefinition source(final List<String> params) {
        return scopedSource(params.stream().map(TableSpec.Param::of).toList());
    }

    /** A source whose table declares params with explicit provenance. */
    private static SourceDefinition scopedSource(final List<TableSpec.Param> params) {
        final TableSpec table = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(), params);
        return new SourceDefinition("fs", HealthyTestPlugin.PLUGIN_ID, Map.of(), List.of(table));
    }

    @Test
    void refusesATableWhoseParamThePluginDoesNotSupport() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of()));
        final IllegalArgumentException thrown =
                assertThrows(IllegalArgumentException.class, () -> h.startSource(source(List.of("dir"))));
        // Both sides named: the fix is in one of them and an operator cannot know which.
        assertTrue(thrown.getMessage().contains("files"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("dir"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(HealthyTestPlugin.PLUGIN_ID), thrown.getMessage());
    }

    @Test
    void acceptsATableWhoseParamThePluginDeclares() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of("dir")), ScopedTestPlugin.class);
        assertDoesNotThrow(() -> h.startSource(source(List.of("dir"))));
    }

    /**
     * A plugin whose params are named by its config (#318) declares {@code ANY_PARAM}, and a table may
     * then declare any param. The refusal is otherwise unchanged: a plugin naming a DIFFERENT param is
     * still refused above, so this is the sentinel, not a loosened check.
     */
    @Test
    void acceptsAnyParamForAPluginThatDeclaresAnyParam() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of(PluginDescriptor.ANY_PARAM)),
                ScopedTestPlugin.class);
        assertDoesNotThrow(() -> h.startSource(source(List.of("dir", "account"))));
    }

    /** ...and a plugin naming one other param is not mistaken for one that accepts any. */
    @Test
    void refusesAParamThatIsNeitherNamedNorCoveredByAnyParam() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of("dir")), ScopedTestPlugin.class);
        assertThrows(IllegalArgumentException.class, () -> h.startSource(source(List.of("dir", "account"))));
    }

    /**
     * The refusal covers RECONCILE, which is the path metadata actually takes — `startSource` is the
     * explicit call almost nothing makes.
     *
     * <p>A reconcile contains a per-source failure rather than throwing it, so the assertion is that
     * `fs` failed and never started. Had the check lived only in the public wrapper, every test above
     * would still pass and no real deployment would be covered by any of them.
     */
    @Test
    void reconcileRefusesAnUndeclaredParamRatherThanStartingTheSource() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of()));
        final ReconcileResult result = h.reconcile(List.of(source(List.of("dir"))));
        assertTrue(result.failed().containsKey("fs"),
                "expected a contained failure for 'fs', got: " + result);
        assertTrue(result.started().isEmpty(), "the source must not have started: " + result);
    }

    /**
     * A params-only change RESTARTS the source rather than passing unnoticed.
     *
     * <p>This pins the reconcile DIFF, not the restart: `params` is a component of {@link TableSpec}, so
     * two specs differing only in scope are unequal and the change is seen. If it ever stopped being
     * seen, `sameSource` would report no semantic change at all — the source would keep serving the old
     * scope, no action would be reported, and nothing anywhere would say so.
     */
    @Test
    void aParamsOnlyChangeRestartsTheSource() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of("dir")), ScopedTestPlugin.class);
        h.startSource(source(List.of()));
        final ReconcileResult result = h.reconcile(List.of(source(List.of("dir"))));
        assertTrue(result.allSucceeded(), "expected a clean reconcile, got: " + result.failed());
        assertTrue(result.restarted().contains("fs"),
                "a scope change must restart the source, not pass unnoticed: " + result);
    }

    /**
     * A descriptor is a CLAIM; the override is the capability.
     *
     * <p>{@link HealthyTestPlugin} overrides only the unscoped `subscribe`, so declaring `dir` in its
     * descriptor buys nothing: the scoped call would delegate, the params would be dropped, and the
     * plugin would serve the whole table while every declaration said it was scoped. This is the one
     * failure the descriptor check cannot see, because the descriptor is the thing that is lying.
     */
    @Test
    void refusesAPluginThatDeclaresAParamButNeverOverrodeTheScopedSubscribe() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of("dir")));
        final IllegalArgumentException thrown =
                assertThrows(IllegalArgumentException.class, () -> h.startSource(source(List.of("dir"))));
        assertTrue(thrown.getMessage().contains("does not override the scoped subscribe"),
                thrown.getMessage());
    }

    /** ...and a plugin that DID override it starts, which is the half that proves the guard is not always-on. */
    @Test
    void acceptsAPluginThatOverrodeTheScopedSubscribe() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of("dir")), ScopedTestPlugin.class);
        assertDoesNotThrow(() -> h.startSource(source(List.of("dir"))));
    }

    /**
     * ENTITLEMENT (ADR-0035 §6): a param the plugin uses to decide what a caller may see takes its
     * value from the session, so a document declaring it `client` is refused.
     *
     * <p>Refusing the DECLARATION rather than the value means the widening cannot exist at all: there
     * is no window in which a caller supplies its own tenant and the check has not run yet.
     */
    @Test
    void refusesAnEntitlementParamThatAClientCouldSupply() {
        final DefaultPluginHost h =
                hostFor(descriptor(Set.of("dir"), Set.of("dir")), ScopedTestPlugin.class);
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> h.startSource(scopedSource(List.of(TableSpec.Param.of("dir")))));
        assertTrue(thrown.getMessage().contains("entitlement-bearing"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("principal"), thrown.getMessage());
    }

    /** The same param declared `principal` is exactly what the rule asks for, and starts. */
    @Test
    void acceptsAnEntitlementParamTakenFromTheSession() {
        final DefaultPluginHost h =
                hostFor(descriptor(Set.of("dir"), Set.of("dir")), ScopedTestPlugin.class);
        assertDoesNotThrow(() -> h.startSource(scopedSource(
                List.of(new TableSpec.Param("dir", TableSpec.Provenance.PRINCIPAL)))));
    }

    /**
     * `literal` is not a substitute for `principal`.
     *
     * <p>A literal is fixed by the document, so it cannot be *widened by a client* — which is why it
     * is tempting to allow. It is still refused: a document-wide constant grants every session the
     * same entitlement, which is the opposite of an entitlement.
     */
    @Test
    void refusesAnEntitlementParamPinnedToALiteral() {
        final DefaultPluginHost h =
                hostFor(descriptor(Set.of("dir"), Set.of("dir")), ScopedTestPlugin.class);
        assertThrows(IllegalArgumentException.class, () -> h.startSource(scopedSource(
                List.of(new TableSpec.Param("dir", TableSpec.Provenance.LITERAL)))));
    }

    /**
     * A table with no params starts against a plugin that declares none — which is every source that
     * existed before this ADR, and the half of the refusal that proves it is not simply always-on.
     */
    @Test
    void aTableWithNoParamsIsUnaffected() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of()));
        assertDoesNotThrow(() -> h.startSource(source(List.of())));
    }

    /**
     * A PULL table whose plugin never declared SNAPSHOT refuses to start.
     *
     * <p>Declaring the capability is not the same as implementing `snapshot` — every subscribe source
     * may implement that, since it has always been the adjunct serving the snapshot service — so the
     * capability is the only honest signal that a plugin agreed to be DRIVEN. Without this the table
     * would simply never be fed, and an empty panel would be the only evidence.
     */
    @Test
    void aPullTableWhosePluginCannotBeDrivenIsRefused() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of()));
        final TableSpec pulled = new TableSpec("plainpull", List.of("dir"),
                TableSpec.of("plainpull", List.of("dir")).schema(), Map.of(), List.of(),
                TableSpec.Feed.polled(java.time.Duration.ZERO));
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> h.startSource(new SourceDefinition("fs", HealthyTestPlugin.PLUGIN_ID, Map.of(),
                        List.of(pulled))));

        assertTrue(thrown.getMessage().contains("does not declare the SNAPSHOT capability"),
                thrown.getMessage());
    }
}
