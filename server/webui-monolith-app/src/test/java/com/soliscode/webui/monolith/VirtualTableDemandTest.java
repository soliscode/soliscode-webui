/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.monolith.MarketDataBackend.TableHandle;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.view.MaterializedTable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The UI server's demand set = its served sources UNION every virtual table's physical-source closure (#45). */
class VirtualTableDemandTest {

    /** Records the last (full-set) demand declared. */
    /** A source scoped by `dir`, and the tables a virtual one can be built over it. */
    /** No store handover: these cases are about the published demand, not about fencing. */
    private static final Consumer<Set<TableScope>> NO_STORES = scopes -> { };

    private static final String SCOPED_SOURCE = """
            {"id":"files","type":"source","source":"s","key":["dir","name"],
             "params":[{"id":"dir","column":"dir","type":"string","required":true}],
             "columns":[{"id":"dir","type":"string"},{"id":"name","type":"string"},
                        {"id":"size","type":"int64"}]}""";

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
        // NO_STORES explicitly: these cases assert the published DEMAND, not a store fence, and that is
        // now stated at the call site instead of inherited from a default. The default is what let the
        // production wiring go unpinned for eight rounds (#242, review rounds 8-9).
        return new DemandCoordinator(publisher, NO_STORES, new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable command, final long delay,
                    final TimeUnit unit) {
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

    /**
     * A session's scope on a VIRTUAL table reaches the wire as the PHYSICAL scope it implies.
     *
     * <p>The session holds the scope it subscribed with — the membership predicate and the
     * per-session cap both need that one — but a virtual table's id means nothing to an adapter. So
     * the translation happens at the demand boundary, which also means a virtual id can never leak
     * into a published set.
     */
    @Test
    void aSessionsVirtualScopeIsPublishedAsThePhysicalOneItImplies() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        final DemandCoordinator coordinator = inlineCoordinator(publisher);
        final Map<String, TableHandle> tables = new java.util.concurrent.ConcurrentHashMap<>();
        tables.put("files", new TableHandle(new MaterializedTable("files"), List.of(),
                List.of(new ScopeParam("dir", "dir", "string", true, "client", List.of(), null, null))));
        new VirtualTableService(tables, (ref, schema) -> { }, coordinator, Set.of(), Set.of("files"))
                .onActivated(def("{ \"tables\": [ " + SCOPED_SOURCE + """
                    , {"id":"big","type":"virtual","key":["dir","name"],
                       "params":[{"id":"folder","column":"dir","type":"string","required":true}],
                       "pipeline":[{"op":"filter","input":"files","expr":"size > 0",
                                    "paramMap":{"files":{"dir":{"ref":"folder"}}}}]} ] }"""));

        coordinator.sessionScopes("s1", Set.of(new TableScope("big",
                FieldMap.builder().put("folder", "/home").build())));

        assertEquals(Set.of(new TableScope("files", FieldMap.builder().put("dir", "/home").build())),
                coordinator.currentDemand(),
                "the published demand names the SOURCE at the source's scope — never `big`");
    }

    /**
     * ...and slice 3's blanket refusal is narrowed to exactly what still cannot be resolved.
     *
     * <p>It used to drop a virtual table's whole closure whenever it contained any parameterised
     * table. That was right while no scope could travel. Now a wholly-literal chain is demanded at
     * its fixed scope, and only a `ref` that nothing has supplied yet waits for a subscription.
     */
    @Test
    void aWhollyLiteralChainIsDemandedFromMetadata() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        final DemandCoordinator coordinator = inlineCoordinator(publisher);
        final Map<String, TableHandle> tables = new java.util.concurrent.ConcurrentHashMap<>();
        tables.put("files", new TableHandle(new MaterializedTable("files"), List.of(),
                List.of(new ScopeParam("dir", "dir", "string", true, "client", List.of(), null, null))));
        new VirtualTableService(tables, (ref, schema) -> { }, coordinator, Set.of(), Set.of("files"))
                .onActivated(def("{ \"tables\": [ " + SCOPED_SOURCE + """
                    , {"id":"pinned","type":"virtual","key":["dir","name"],
                       "pipeline":[{"op":"filter","input":"files","expr":"size > 0",
                                    "paramMap":{"files":{"dir":{"literal":"/home"}}}}]} ] }"""));

        assertEquals(Set.of(new TableScope("files", FieldMap.builder().put("dir", "/home").build())),
                coordinator.currentDemand(),
                "nothing else would ever demand it: the table declares no params, so no"
                        + " subscription carries a scope for it");
    }


    /**
     * A scope held for a virtual table that is no longer served RETRACTS (Codex, !396).
     *
     * <p>The translator returned identity for any id it did not recognise as virtual — right for a
     * source subscription, wrong for a session still holding a scope for a table the activation just
     * unserved. Until the async fence reaches that session, identity REPUBLISHES a virtual table id
     * no adapter has heard of, and keeps demanding it. Expanding to nothing is what unserving meant.
     */
    @Test
    void aScopeForAnUnservedVirtualTableRetracts() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        final DemandCoordinator coordinator = inlineCoordinator(publisher);
        final Map<String, TableHandle> tables = new java.util.concurrent.ConcurrentHashMap<>();
        tables.put("files", new TableHandle(new MaterializedTable("files"), List.of(),
                List.of(new ScopeParam("dir", "dir", "string", true, "client", List.of(), null, null))));
        final VirtualTableService service = new VirtualTableService(tables, (ref, schema) -> { },
                coordinator, Set.of(), Set.of("files"));
        final String withBig = "{ \"tables\": [ " + SCOPED_SOURCE + """
            , {"id":"big","type":"virtual","key":["dir","name"],
               "params":[{"id":"folder","column":"dir","type":"string","required":true}],
               "pipeline":[{"op":"filter","input":"files","expr":"size > 0",
                            "paramMap":{"files":{"dir":{"ref":"folder"}}}}]} ] }""";

        service.onActivated(def(withBig));
        coordinator.sessionScopes("s1", Set.of(new TableScope("big",
                FieldMap.builder().put("folder", "/home").build())));
        assertEquals(1, coordinator.currentDemand().size(), "served: the source is demanded");

        // `big` is gone from the definition; the session still holds its scope.
        service.onActivated(def("{ \"tables\": [ " + SCOPED_SOURCE + " ] }"));

        assertEquals(Set.of(), coordinator.currentDemand(),
                "the demand retracts rather than republishing a table id no adapter knows");
    }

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

    private static RecordDelta file(final String dir, final String name) {
        return new RecordDelta.Upsert(RecordKey.of(dir + "/" + name), FieldMap.builder()
                .string("dir", dir).string("name", name).int64("size", 10L).build());
    }

    /**
     * A scoped virtual table KEEPS the rows it derives from a live input, even with no scope held for
     * it — which is the state a first subscription to it is seeded from.
     *
     * <p>Named for what it can observe. It drives a coordinator built with the handover-less
     * constructor, so {@code tellStores} is never called here and this case cannot see a fence either
     * way; {@code onlySourceStoresAreFenced} is where the skip is pinned, and
     * {@code aScopeReleasedAtTheCoordinatorLeavesTheStoreThatHoldsItsRows} is where the composition is.
     * An earlier name promised an observation about fencing that this test does not make.
     *
     * <p>It was, for three review rounds, and every round found the same hole from a different angle.
     * The general form: such a fence can only be armed from scopes held against the table's OWN id, so
     * until a session subscribes to it nothing is demanded and the fence refuses everything — and
     * nothing repopulates it afterwards, because {@code MaterializedTable.tap()} replays rows only at
     * attach and {@code scopeDemand} only evicts. Subscribing to {@code big{/a}} and later to
     * {@code big{/b}} is then permanently empty for {@code /b} whenever a direct subscriber already
     * holds {@code files{dir=/b}} open, since the published physical demand does not change and the
     * host has no reason to resend anything.
     *
     * <p>So the rows a virtual table derives from a LIVE input are kept, even though no session holds
     * a scope for the virtual table itself. That is the state a first subscription to it is seeded
     * from. What removes them is their input going away, which arrives as a {@code Delete} through the
     * tap — the path virtual tables already depend on for every other reason a row leaves a source.
     */
    @Test
    void aScopedVirtualTableKeepsTheRowsItDerivesFromALiveInput() {
        final RecordingDemandPublisher publisher = new RecordingDemandPublisher();
        final DemandCoordinator coordinator = inlineCoordinator(publisher);
        final Map<String, TableHandle> tables = new java.util.concurrent.ConcurrentHashMap<>();
        final MaterializedTable files = new MaterializedTable("files");
        tables.put("files", new TableHandle(files, List.of(),
                List.of(new ScopeParam("dir", "dir", "string", true, "client", List.of(), null, null))));
        // The input is resident for two scopes. NOTHING holds a scope for `big` — the case a fence
        // cannot distinguish from "released", and the one it got wrong.
        files.apply(file("/home", "f1"));
        files.apply(file("/etc", "f2"));

        new VirtualTableService(tables, (ref, schema) -> { }, coordinator, Set.of(), Set.of("files"))
                .onActivated(def("{ \"tables\": [ " + SCOPED_SOURCE + """
                    , {"id":"big","type":"virtual","key":["dir","name"],
                       "params":[{"id":"folder","column":"dir","type":"string","required":true}],
                       "pipeline":[{"op":"filter","input":"files","expr":"size > 0",
                                    "paramMap":{"files":{"dir":{"ref":"folder"}}}}]} ] }"""));

        final MaterializedTable big = tables.get("big").table();
        assertEquals(2, big.size(),
                "both resident input scopes are derived and KEPT: a first subscription to `big` is "
                        + "seeded from this, and no demand change would ever refill it");

        // And a later row for either scope still lands — the table is unfenced, not merely pre-seeded.
        files.apply(file("/etc", "f3"));
        assertEquals(3, big.size(), "a derived table admits what its live input produces");
    }

    /**
     * The fence is handed to SOURCE stores and withheld from virtual output stores.
     *
     * <p>Asserted on {@code tellStores} directly, because the sibling case above cannot see this: it
     * drives a {@code VirtualTableService} whose coordinator has the no-op handover consumer, so
     * nothing ever calls the backend's side. Discovered by mutation — removing the skip left that case
     * green, which is the shape this repo keeps paying for.
     *
     * <p>Both halves matter. Withholding it from {@code big} is the fix; still applying it to
     * {@code files} is what #242 actually is, and a narrowing that quietly stopped fencing everything
     * would also pass a one-sided assertion.
     */
    @Test
    void onlySourceStoresAreFenced() {
        final MaterializedTable files = new MaterializedTable("files");
        final MaterializedTable big = new MaterializedTable("big");
        // The SOURCE's param id differs from its row column (`folder` -> `dir`) deliberately: a demand
        // scope names PARAMS and a row carries COLUMNS, so this is the pairing that exercises
        // `ScopeMembership.byColumn` on the live path. With an identity param it does not matter
        // whether the re-key happens at all, and an earlier version of this case had the differing
        // param only on the DERIVED handle — the one that is skipped — so dropping the re-key left it
        // green while a real source with id != column would have refused every demanded row.
        final ScopeParam folder = new ScopeParam("folder", "dir", "string", true, "client", List.of(),
                null, null);
        final Map<String, TableHandle> served = new java.util.LinkedHashMap<>();
        served.put("files", new TableHandle(files, List.of(), List.of(folder)));
        // `derived` is on the HANDLE, in the same put that makes the table reachable. It used to be
        // read from `VirtualTableService`'s contract, which is assigned AFTER the handle is published —
        // so a demand publish in that window fenced a virtual output as if it were a source and, since
        // later publishes then skip it, never cleared the fence. A review Blocker; one write now.
        served.put("big", new TableHandle(big, List.of(), List.of(folder), true));

        MarketDataBackend.tellStores(served,
                Set.of(new TableScope("files", FieldMap.builder().put("folder", "/home").build())));

        files.apply(file("/home", "f1"));
        files.apply(file("/etc", "f2"));
        assertEquals(1, files.size(),
                "the SOURCE store is fenced to the demanded scope, re-keyed from the param id it was "
                        + "demanded under to the column the rows carry — this is #242");

        big.apply(file("/home", "f1"));
        big.apply(file("/etc", "f2"));
        assertEquals(2, big.size(),
                "and the virtual output store is NOT fenced: nothing holds a scope for `big`, and a "
                        + "fence armed from that would refuse everything with no path to refill it");
        assertTrue(served.get("big").derived(),
                "and the skip is driven by the handle, not by a separately-updated contract");
    }

    private static AppDefinition def(final String json) {
        return new AppDefinition("app", "1", "etag", json);
    }
}
