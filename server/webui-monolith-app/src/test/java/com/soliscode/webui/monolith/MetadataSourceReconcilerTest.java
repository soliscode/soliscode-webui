package com.soliscode.webui.monolith;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.plugin.host.PluginHost;
import com.soliscode.webui.plugin.host.ReconcileResult;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.SourceHandle;
import com.soliscode.webui.plugin.host.SourceStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The metadata → source reconciliation bridge (ADR-0021 / O7): parse dataSources for the group. */
class MetadataSourceReconcilerTest {

    private static final String JSON = """
            {"app":{"id":"a","version":"1"},
             "dataSources":[
               {"id":"src.static","plugin":"soliscode.other"},
               {"id":"prices-sim","plugin":"soliscode.market-simulator","adapterGroup":"monolith",
                "config":{"instrumentCount":"10000","updatesPerTick":"100"},
                "inboundThrottle":{"maxUpdatesPerSecPerKey":10,"coalesce":true}}],
             "tables":[
               {"id":"prices","type":"source","source":"prices-sim","key":["symbol"],
                "columns":[{"id":"symbol","type":"string"}]},
               {"id":"blotter","type":"source","source":"prices-sim","key":["id"],
                "columns":[{"id":"id","type":"string"}]},
               {"id":"tree","type":"source","source":"src.static","key":["id"],
                "columns":[{"id":"id","type":"string"}]}]}""";

    private static AppDefinition def(final String json) {
        return new AppDefinition("a", "1", "etag", json);
    }

    @Test
    void reconcilesOnlyThisGroupsSourcesWithConfigTablesAndThrottle() {
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "monolith").onActivated(def(JSON));

        assertNotNull(host.lastDesired, "reconcile was called");
        assertEquals(1, host.lastDesired.size(), "only the monolith-group source is managed");
        final SourceDefinition prices = host.lastDesired.get(0);
        assertEquals("prices-sim", prices.sourceId());
        assertEquals("soliscode.market-simulator", prices.pluginId());
        assertEquals("10000", prices.config().get("instrumentCount"));
        assertEquals("100", prices.config().get("updatesPerTick"));
        // Its tables are the source-tables bound to it — prices + blotter, NOT the out-of-group tree.
        assertEquals(Set.of("prices", "blotter"),
                prices.tables().stream().map(TableSpec::tableId).collect(Collectors.toSet()));
        assertEquals(10, prices.throttle().maxUpdatesPerSecPerKey());
    }

    /**
     * A table's declared params travel with its {@link TableSpec} (ADR-0035).
     *
     * <p>Nothing else carries them. Without this the plugin host's refusal could never fire and a
     * scoped source would never learn its scope — the SPI able to express a thing that never reaches
     * it, which is the shape of gap that reads as "implemented" right up until someone uses it.
     */
    @Test
    void aTablesDeclaredParamsTravelWithItsSpec() {
        final String json = """
                {"app":{"id":"a","version":"1"},
                 "dataSources":[
                   {"id":"fs","plugin":"soliscode.fs","adapterGroup":"monolith"}],
                 "tables":[
                   {"id":"files","type":"source","source":"fs","key":["dir","path"],
                    "columns":[{"id":"dir","type":"string"},{"id":"path","type":"string"}],
                    "params":[{"id":"dir","type":"string"}]},
                   {"id":"plain","type":"source","source":"fs","key":["id"],
                    "columns":[{"id":"id","type":"string"}]}]}""";
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "monolith").onActivated(def(json));

        final SourceDefinition source = host.lastDesired.get(0);
        final TableSpec files = source.tables().stream()
                .filter(t -> "files".equals(t.tableId())).findFirst().orElseThrow();
        assertEquals(List.of("dir"), files.params());
        // ...and a table that declares none still carries none, which is every existing table.
        final TableSpec plain = source.tables().stream()
                .filter(t -> "plain".equals(t.tableId())).findFirst().orElseThrow();
        assertTrue(plain.params().isEmpty(), "an unscoped table stays unscoped");
    }

    @Test
    void anotherGroupReconcilesNothing() {
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "md-adapters").onActivated(def(JSON));
        assertTrue(host.lastDesired.isEmpty(), "no dataSource is in the md-adapters group");
    }

    @Test
    void invalidJsonLeavesSourcesUntouched() {
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "monolith").onActivated(def("{ not json"));
        assertNull(host.lastDesired, "a parse failure does not reconcile (sources left as-is)");
    }

    /** A PluginHost that only records the desired set passed to reconcile. */
    private static final class CapturingHost implements PluginHost {

        private List<SourceDefinition> lastDesired;

        @Override
        public void loadPlugins(final Path pluginDir) {
        }

        @Override
        public SourceHandle startSource(final SourceDefinition definition) {
            return null;
        }

        @Override
        public void stopSource(final String sourceId) {
        }

        @Override
        public ReconcileResult reconcile(final Collection<SourceDefinition> desired) {
            this.lastDesired = new ArrayList<>(desired);
            return new ReconcileResult(Set.of(), Set.of(), Set.of(), Set.of(), Map.of());
        }

        @Override
        public Collection<SourceStatus> status() {
            return List.of();
        }
    }
}
