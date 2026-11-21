/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The compatibility promise ADR-0035 §2 rests on, and the detection it enables.
 *
 * <p>The widened {@code subscribe} and the extended {@link PluginDescriptor} are only affordable
 * because a plugin nobody rebuilt keeps <em>linking and behaving</em> as it did: the old constructors
 * and the old method signatures resolve to the same bytecode, and a new default method is binary
 * compatible for an implementor. That is a claim about code which does not exist in this repository —
 * every plugin an operator has written — so it is asserted here against a plugin written the old way
 * rather than assumed.
 *
 * <p><strong>It is not a claim that the records are unchanged.</strong> Adding a component changes the
 * generated {@code toString}/{@code hashCode}, the canonical constructor reflection reports, and the
 * arity a deconstruction pattern must use. Source that reflects over record components, or matches on
 * them positionally, must be updated — which is why the host SPI takes a minor version bump rather
 * than pretending nothing moved.
 */
class SubscriptionParamsTest {

    private static final TableSpec TABLE = new TableSpec("t", List.of("k"),
            TableSchema.of(new TableSchema.Column("k", FieldType.STRING)), java.util.Map.of());

    /** The lifecycle both fixtures need and neither exercises — {@link Plugin}, not this ADR. */
    private abstract static class InertPlugin implements DataSourcePlugin {
        @Override
        public void init(final PluginContext context) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public HealthStatus health() {
            return HealthStatus.up();
        }
    }

    /** A plugin written before ADR-0035: it overrides neither the widened form nor `repoint`. */
    private static final class LegacyPlugin extends InertPlugin {
        private TableSpec sawTable;

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor("legacy", Version.of(1, 0, 0), Version.of(1, 0, 0),
                    Set.of(Capability.SUBSCRIBE), Set.of(), null);
        }

        @Override
        public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
            sawTable = table;
            return () -> { };
        }
    }

    /** A plugin written after it: it honours params, and says which it understands. */
    private static final class ScopedPlugin extends InertPlugin {
        private FieldMap sawParams;

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor("scoped", Version.of(1, 0, 0), Version.of(1, 0, 0),
                    Set.of(Capability.SUBSCRIBE), Set.of(), null, Set.of("dir", "tenantId"),
                    Set.of("tenantId"));
        }

        @Override
        public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
                final SubscriptionListener listener) {
            sawParams = request.params();
            return () -> { };
        }
    }

    /**
     * The widened call reaches an un-widened plugin's old method, unchanged.
     *
     * <p>This is the whole compatibility promise in one assertion: an existing plugin keeps serving,
     * and the params it cannot use are simply not offered to it.
     */
    @Test
    void theWidenedCallDelegatesForAPluginThatNeverHeardOfIt() {
        final LegacyPlugin plugin = new LegacyPlugin();
        plugin.subscribe(TABLE, SubscriptionRequest.of(FieldMap.builder().put("dir", "/home").build()),
                new NoopListener());
        assertSame(TABLE, plugin.sawTable, "the legacy path should have been taken");
    }

    /** ...and a widened plugin receives the params rather than the delegation. */
    @Test
    void aWidenedPluginReceivesTheParams() {
        final ScopedPlugin plugin = new ScopedPlugin();
        plugin.subscribe(TABLE, SubscriptionRequest.of(FieldMap.builder().put("dir", "/home").build()),
                new NoopListener());
        assertEquals("/home", plugin.sawParams.getString("dir"));
    }

    /**
     * The two are distinguishable at the class level — the mechanism {@code DefaultPluginHost}'s
     * refusal is built on, pinned here because this module is where the SPI shape lives.
     *
     * <p>The enforcement itself is {@code ScopedSourceRefusalTest}: a source whose table declares
     * params refuses to start unless its plugin overrode the scoped overload, because a descriptor
     * that advertises a param it cannot honour is the one lie the descriptor check cannot catch.
     *
     * <p>ADR-0035 §2 is explicit that this is a COMPATIBILITY guard and not a trust mechanism — it
     * catches a plugin nobody rebuilt, and not one that overrides and then ignores. That second case is
     * caught at INGEST, where {@code SourceIngestBridge.outOfScope} drops a row that disagrees with its
     * stream's scope; the descriptor and the TCK make the author find out at their desk instead of from
     * a short panel (#210). This asserts only what it claims to.
     */
    @Test
    void anUnWidenedPluginIsDetectable() throws Exception {
        assertTrue(widened(new ScopedPlugin()), "a widened plugin reports widened");
        assertFalse(widened(new LegacyPlugin()), "an un-widened plugin reports un-widened");
    }

    private static boolean widened(final DataSourcePlugin plugin) throws Exception {
        final Method method = plugin.getClass().getMethod("subscribe", TableSpec.class,
                SubscriptionRequest.class, SubscriptionListener.class);
        return !method.isDefault();
    }

    /** The old descriptor shape still constructs, and declares no params. */
    @Test
    void theLegacyDescriptorShapeStillWorks() {
        final PluginDescriptor descriptor = new LegacyPlugin().descriptor();
        assertEquals(Set.of(), descriptor.supportedParams());
        assertEquals(Set.of(), descriptor.entitlementParams());
    }

    /**
     * An entitlement-bearing param the plugin does not otherwise support cannot be declared.
     *
     * <p>Such a declaration can never fire — no table may use the param, so the rule requiring it be
     * `principal` never applies — and a security rule that silently does not apply is worse than one
     * that is absent, because it reads as protection.
     */
    @Test
    void anEntitlementParamMustBeSupported() {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> new PluginDescriptor("p", Version.of(1, 0, 0), Version.of(1, 0, 0),
                        Set.of(Capability.SUBSCRIBE), Set.of(), null, Set.of("dir"),
                        Set.of("tenantId")));
        assertTrue(thrown.getMessage().contains("subset"), thrown.getMessage());
    }

    /**
     * {@code ANY_PARAM} supports every param id (#318), and a plugin naming params supports only those.
     */
    @Test
    void anyParamSupportsEveryParamAndANamedSetOnlyItsOwn() {
        final PluginDescriptor any = new PluginDescriptor("p", Version.of(1, 0, 0), Version.of(0, 6, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of(PluginDescriptor.ANY_PARAM), Set.of());
        assertTrue(any.supportsParam("account"));
        final PluginDescriptor named = new PluginDescriptor("p", Version.of(1, 0, 0), Version.of(0, 6, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
        assertTrue(named.supportsParam("dir"));
        assertTrue(!named.supportsParam("account"), "a named set does not support another param");
    }

    /**
     * ...but "every param is entitlement-bearing" names nothing the host could check, so it is refused
     * even though {@code "*"} is in {@code supportedParams} and the subset rule alone would pass it.
     */
    @Test
    void anyParamIsNotAnEntitlementParam() {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> new PluginDescriptor("p", Version.of(1, 0, 0), Version.of(0, 6, 0),
                        Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of(PluginDescriptor.ANY_PARAM),
                        Set.of(PluginDescriptor.ANY_PARAM)));
        assertTrue(thrown.getMessage().contains("not one"), thrown.getMessage());
    }

    /** The pull path carries params too — the gap that made the motivating source unbuildable. */
    @Test
    void theSnapshotRequestCarriesParams() {
        final FieldMap params = FieldMap.builder().put("dir", "/etc").build();
        assertEquals("/etc", SnapshotRequest.of(params, 100).params().getString("dir"));
        // ...and the pre-ADR-0035 shapes still mean what they meant.
        assertEquals(0, SnapshotRequest.of(100).params().size());
        assertEquals(0, new SnapshotRequest(Optional.empty(), 100).params().size());
    }

    /**
     * `repoint` refuses rather than silently doing nothing — which is now its WHOLE behaviour, because
     * nothing calls it (#222, ADR-0039).
     *
     * <p>Kept, not deleted with the claim it used to support. The method is still on the published SPI,
     * so what its default does is still a contract: a plugin author who implements it against the
     * default's shape should find the default honest. What changed is only the surrounding story — the
     * host was never on the other end.
     */
    @SuppressWarnings("deprecation")   // deprecated BECAUSE nothing calls it; this is what asserts that
    @Test
    void repointDefaultsToRefusingRatherThanIgnoring() {
        final Subscription subscription = () -> { };
        assertThrows(UnsupportedOperationException.class,
                () -> subscription.repoint(FieldMap.empty()));
    }

    private static final class NoopListener implements SubscriptionListener {
        @Override
        public void onRecord(final com.soliscode.webui.common.record.RecordKey key,
                final FieldMap fields) {
        }

        @Override
        public void onPatch(final com.soliscode.webui.common.record.RecordKey key,
                final FieldMap changed) {
        }

        @Override
        public void onDelete(final com.soliscode.webui.common.record.RecordKey key) {
        }

        @Override
        public void onClear() {
        }
    }
}
