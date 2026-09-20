package com.soliscode.webui.monolith;

import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The UI server's demand set = its served sources UNION every virtual table's physical-source closure (#45). */
class VirtualTableDemandTest {

    /** Records the last (full-set) demand declared. */
    private static final class RecordingDemandPublisher implements DemandPublisher {
        private Set<String> lastDemand;
        private int calls;

        @Override
        public void demand(final Set<String> tableIds) {
            this.lastDemand = tableIds;
            this.calls++;
        }

        @Override
        public void demandScopes(final Set<TableScope> scopes) {
            this.lastDemand = scopes.stream().map(TableScope::tableId).collect(Collectors.toSet());
            this.calls++;
        }

        @Override
        public void close() {
        }
    }

    /**
     * A coordinator that publishes INLINE, so a test asserts on the union rather than on a timer.
     *
     * <p>Since ADR-0035 `VirtualTableDemand` contributes to a coordinator rather than publishing:
     * demand is a full-set replace per UI server, so metadata and the live subscriptions writing
     * independently would clobber each other last-writer-wins.
     */
    private static DemandCoordinator inlineCoordinator(final DemandPublisher publisher) {
        return new DemandCoordinator(publisher, new java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            @Override
            public java.util.concurrent.ScheduledFuture<?> schedule(final Runnable command,
                    final long delay, final java.util.concurrent.TimeUnit unit) {
                command.run();
                return super.schedule(() -> { }, 0, unit);
            }
        });
    }

    /**
     * The demand half of {@link VirtualTableService}, with no tables to serve.
     *
     * <p>Serving and demand come from ONE activation snapshot since slice 5b (they were two
     * listeners parsing the same document). An empty served-table map means every virtual table is
     * skipped for want of a materialized input — which is what this test wants: the demand
     * contribution is computed from the CATALOG, and is a statement about what would be needed.
     */
    private static VirtualTableService demandOnly(final DemandCoordinator coordinator,
            final Set<String> base, final Set<String> withParams) {
        return new VirtualTableService(new java.util.concurrent.ConcurrentHashMap<>(),
                (ref, schema) -> { }, coordinator, base, withParams);
    }

    @Test
    void demandsBaseSourcesPlusEachVirtualTablesPhysicalClosure() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        demandOnly(inlineCoordinator(publisher), Set.of("prices"), Set.of()).onActivated(def("""
                { "tables": [
                  {"id":"prices","type":"source","source":"s","key":["symbol"],
                   "columns":[{"id":"symbol","type":"string"},{"id":"qty","type":"int64"}]},
                  {"id":"quotes","type":"source","source":"s","key":["symbol"],
                   "columns":[{"id":"symbol","type":"string"},{"id":"last","type":"float64"}]},
                  {"id":"other","type":"source","source":"s","key":["k"],"columns":[{"id":"k","type":"string"}]},
                  {"id":"enriched","type":"virtual","key":["symbol"],"pipeline":[
                    {"op":"filter","input":"prices","expr":"qty != 0"},
                    {"op":"join","right":"quotes","on":{"symbol":"symbol"},"select":{"last":"last"}}
                  ]}
                ] }"""));

        assertEquals(Set.of("prices", "quotes"), publisher.lastDemand,
                "base ∪ the virtual table's physical closure; the unreferenced 'other' source is excluded");
    }

    @Test
    void reachesPhysicalSourcesThroughAVirtualTableOverAVirtualTable() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        demandOnly(inlineCoordinator(publisher), Set.of(), Set.of()).onActivated(def("""
                { "tables": [
                  {"id":"src","type":"source","source":"s","key":["k"],
                   "columns":[{"id":"k","type":"string"},{"id":"v","type":"int64"}]},
                  {"id":"mid","type":"virtual","key":["k"],
                   "pipeline":[{"op":"filter","input":"src","expr":"v > 0"}]},
                  {"id":"top","type":"virtual","key":["k"],
                   "pipeline":[{"op":"derive","input":"mid","columns":[{"id":"vv","type":"int64","expr":"v * 2"}]}]}
                ] }"""));

        assertEquals(Set.of("src"), publisher.lastDemand,
                "the transitive closure reaches the physical source through the intermediate virtual table");
    }

    @Test
    void withNoVirtualTablesDemandsJustTheBase() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        demandOnly(inlineCoordinator(publisher), Set.of("prices", "blotter"), Set.of()).onActivated(def("""
                { "tables": [
                  {"id":"prices","type":"source","source":"s","key":["k"],"columns":[{"id":"k","type":"string"}]}
                ] }"""));

        assertEquals(Set.of("prices", "blotter"), publisher.lastDemand);
    }

    @Test
    void recomputesTheFullSetOnEachActivationDroppingAStaleSource() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        final VirtualTableService demand =
                demandOnly(inlineCoordinator(publisher), Set.of("prices"), Set.of());
        // A virtual table over 'quotes' pulls it into the demand.
        demand.onActivated(def("""
                { "tables": [
                  {"id":"prices","type":"source","source":"s","key":["k"],"columns":[{"id":"k","type":"string"}]},
                  {"id":"quotes","type":"source","source":"s","key":["symbol"],
                   "columns":[{"id":"symbol","type":"string"},{"id":"last","type":"float64"}]},
                  {"id":"q","type":"virtual","key":["symbol"],
                   "pipeline":[{"op":"filter","input":"quotes","expr":"last > 0.0"}]}
                ] }"""));
        assertEquals(Set.of("prices", "quotes"), publisher.lastDemand);

        // Republish without the virtual table: the full-set replace drops the now-unneeded 'quotes'.
        demand.onActivated(def("""
                { "tables": [
                  {"id":"prices","type":"source","source":"s","key":["k"],"columns":[{"id":"k","type":"string"}]},
                  {"id":"quotes","type":"source","source":"s","key":["symbol"],
                   "columns":[{"id":"symbol","type":"string"},{"id":"last","type":"float64"}]}
                ] }"""));
        assertEquals(Set.of("prices"), publisher.lastDemand, "the full-set replace dropped the unneeded 'quotes'");
    }

    @Test
    void fallsBackToBaseDemandOnAParseFailure() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        demandOnly(inlineCoordinator(publisher), Set.of("prices", "blotter"), Set.of())
                .onActivated(def("{ not valid json"));

        assertEquals(Set.of("prices", "blotter"), publisher.lastDemand,
                "an unexpected parse failure still declares the base demand, not an empty set");
        assertEquals(1, publisher.calls, "demand is still declared exactly once");
    }

    private static AppDefinition def(final String json) {
        return new AppDefinition("app", "1", "etag", json);
    }
}
