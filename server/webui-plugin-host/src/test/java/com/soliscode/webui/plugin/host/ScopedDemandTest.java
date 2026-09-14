package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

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
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Params reach a plugin (ADR-0035 §3) — the claim slice 1 could not make.
 *
 * <p>Slice 1 added `SubscriptionRequest`, the widened `subscribe`, the metadata declaration and the
 * host refusals, and nothing ever constructed one: demand was a `Set&lt;String&gt;` of table ids with
 * nowhere to put a scope, so `SourceRuntime` called the unscoped overload and no plugin in any
 * deployment received a param. These tests exist because that gap was invisible from every altitude
 * except this one — every unit test passed, the SPI looked used, and the feature did nothing.
 */
final class ScopedDemandTest {

    private static final String TABLE = "files";

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
        transport.close();
        RecordingScopedPlugin.SEEN.clear();
    }

    private SourceHandle startHost() {
        final PluginDescriptor descriptor = new PluginDescriptor(RecordingScopedPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE), Set.of(), null,
                Set.of("dir"), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, RecordingScopedPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());
        final TableSpec spec = new TableSpec(TABLE, List.of("dir"),
                TableSpec.of(TABLE, List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")));
        return host.startSource(new SourceDefinition("fs", RecordingScopedPlugin.PLUGIN_ID, Map.of(),
                List.of(spec)));
    }

    private static TableScope scope(final String dir) {
        return new TableScope(TABLE, FieldMap.builder().put("dir", dir).build());
    }

    /** The whole point of the slice: a demanded scope's params arrive at the plugin's subscribe. */
    @Test
    void aDemandedScopesParamsReachThePlugin() {
        startHost().demandScopes(Set.of(scope("/home")));

        assertEquals(List.of("/home"), RecordingScopedPlugin.SEEN,
                "the scoped subscribe should have been called with the demanded params");
    }

    /**
     * Two scopes of one table are live AT ONCE — the case a per-table stream cannot represent, and the
     * reason the open map is keyed by scope rather than by table id.
     */
    @Test
    void twoScopesOfOneTableAreOpenSimultaneously() {
        startHost().demandScopes(Set.of(scope("/home"), scope("/etc")));

        assertEquals(Set.of("/home", "/etc"), Set.copyOf(RecordingScopedPlugin.SEEN),
                "both scopes should be subscribed, not one replacing the other");
        assertEquals(2, RecordingScopedPlugin.SEEN.size(), "two subscriptions, not one");
    }

    /** A table declaring no params still takes the old path exactly: one stream, empty params. */
    @Test
    void anUnscopedDemandStillSubscribesOnceWithNoParams() {
        startHost().demand(Set.of(TABLE));

        assertEquals(1, RecordingScopedPlugin.SEEN.size(), "one stream for the unscoped table");
        assertTrue(RecordingScopedPlugin.SEEN.contains(""), "empty params, as before ADR-0035");
    }

    /** Re-declaring the same scope is idempotent — demand is a full-set replace, not an increment. */
    @Test
    void redeclaringTheSameScopeDoesNotReopenIt() {
        final SourceHandle handle = startHost();
        handle.demandScopes(Set.of(scope("/home")));
        handle.demandScopes(Set.of(scope("/home")));

        assertEquals(1, RecordingScopedPlugin.SEEN.size(), "the open scope should not be reopened");
    }

    /** Dropping a scope from the declared set closes its subscription. */
    @Test
    void releasingAScopeClosesItsSubscription() {
        final SourceHandle handle = startHost();
        handle.demandScopes(Set.of(scope("/home"), scope("/etc")));
        handle.demandScopes(Set.of(scope("/home")));

        assertEquals(1, RecordingScopedPlugin.CLOSED.size(), "the released scope should be closed");
    }

    /**
     * A snapshot is served for the scope that ASKED, not for whatever the table happens to hold.
     *
     * <p>All scopes of a table share one last-value cache, and the provider used to serve
     * `cache.rows(tableId)` unconditionally — so a subscriber to `/home` would be handed `/etc`'s rows
     * simply because someone else had opened that directory.
     */
    @Test
    void aSnapshotIsFilteredToTheRequestingScope() throws Exception {
        startHost().demandScopes(Set.of(scope("/home"), scope("/etc")));

        final SnapshotResponse whole = transport
                .requestSnapshot("default", TABLE, new SnapshotRequest()).toCompletableFuture().get();
        assertEquals(2, whole.rows().size(), "both scopes' rows are resident in the shared cache");

        final SnapshotResponse home = transport.requestSnapshot("default", TABLE,
                new SnapshotRequest(0L, FieldMap.builder().put("dir", "/home").build()))
                .toCompletableFuture().get();
        assertEquals(1, home.rows().size(), "only /home's row belongs to /home's scope");
        assertEquals("/home", home.rows().get(0).fields().getString("dir"));
    }

    /**
     * Releasing a scope EVICTS its rows, so they do not outlive the demand that created them.
     *
     * <p>Without this a table's memory bound becomes a navigation-history bound, and the next
     * subscriber to any scope is served rows from directories nobody is looking at. A release is not a
     * deletion — nothing is published — because the source never said those rows ceased to exist.
     */
    @Test
    void releasingAScopeEvictsItsRowsFromTheSharedCache() throws Exception {
        final SourceHandle handle = startHost();
        handle.demandScopes(Set.of(scope("/home"), scope("/etc")));
        handle.demandScopes(Set.of(scope("/home")));

        final SnapshotResponse whole = transport
                .requestSnapshot("default", TABLE, new SnapshotRequest()).toCompletableFuture().get();
        assertEquals(1, whole.rows().size(), "the released scope's rows should be gone: " + whole.rows());
        assertEquals("/home", whole.rows().get(0).fields().getString("dir"));
    }

    /** A plugin that records the params of every scoped subscribe it receives. */
    public static final class RecordingScopedPlugin
            implements com.soliscode.webui.datasource.spi.DataSourcePlugin {

        public static final String PLUGIN_ID = "test.scoped-recording";
        static final List<String> SEEN = new CopyOnWriteArrayList<>();
        static final List<String> CLOSED = new CopyOnWriteArrayList<>();

        public RecordingScopedPlugin() {
        }

        @Override
        public void init(final com.soliscode.webui.datasource.spi.PluginContext ctx) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public com.soliscode.webui.datasource.spi.HealthStatus health() {
            return com.soliscode.webui.datasource.spi.HealthStatus.up();
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                    Set.of(Capability.SUBSCRIBE), Set.of(), null, Set.of("dir"), Set.of());
        }

        @Override
        public com.soliscode.webui.datasource.spi.Subscription subscribe(final TableSpec table,
                final com.soliscode.webui.datasource.spi.SubscriptionRequest request,
                final com.soliscode.webui.datasource.spi.SubscriptionListener listener) {
            final String dir = request.params().has("dir") ? request.params().getString("dir") : "";
            SEEN.add(dir);
            // One row per scope, carrying its param column — which is what makes the row's scope
            // derivable later, and why §3 requires every param to be a column.
            listener.onRecord(com.soliscode.webui.common.record.RecordKey.of(dir),
                    FieldMap.builder().put("dir", dir).build());
            return () -> CLOSED.add(dir);
        }
    }
}
