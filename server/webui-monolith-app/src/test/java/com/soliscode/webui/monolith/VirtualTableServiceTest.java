/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.monolith.MarketDataBackend.TableHandle;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.ColumnType;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.view.MaterializedTable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The metadata's virtual tables run in the UI server by tapping their inputs' materialized tables (#45):
 * seeded from the tap's snapshot, fed the live delta stream, fanned out over upstream virtual tables,
 * rebuilt on change while REUSING the output table, and torn down on undefine.
 */
class VirtualTableServiceTest {

    private static final String PRICES_SOURCE = """
              { "id":"prices","type":"source","source":"s","key":["symbol"],
                "columns":[{"id":"symbol","type":"string"},{"id":"qty","type":"int64"}] }""";

    // A project keeps a bytes column through to the output (no expression stage touches it), so the served
    // schema mapping exercises the fixed COLUMN_TYPE_BYTES case.
    private static final String PROJECT_KEEPS_BYTES = """
            { "tables": [
              { "id":"blobs","type":"source","source":"s","key":["k"],
                "columns":[{"id":"k","type":"string"},{"id":"blob","type":"bytes"}] },
              { "id":"kept","type":"virtual","key":["k"],
                "pipeline":[{"op":"project","input":"blobs","columns":["k","blob"]}] }
            ] }""";

    // A SCOPED source and a virtual table over it that declares a param of its own (ADR-0035 §5).
    // Publishable from 5a; not servable until 5b wires the params onto the handle.
    /** `book`'s own param, as MarketDataBackend puts it on the handle. */
    private static final ScopeParam DESK_PARAM =
            new ScopeParam("desk", "desk", "string", true, "client", List.of(), null, null);

    private static final String SCOPED_OVER_PRICES = """
            { "tables": [
              { "id":"book","type":"source","source":"s","key":["desk","symbol"],
                "params":[{"id":"desk","column":"desk","type":"string","required":true}],
                "columns":[{"id":"desk","type":"string"},{"id":"symbol","type":"string"},
                           {"id":"qty","type":"int64"}] },
              { "id":"scoped","type":"virtual","key":["desk","symbol"],
                "params":[{"id":"desk","column":"desk","type":"string","required":true}],
                "pipeline":[{"op":"filter","input":"book","expr":"qty > 100",
                             "paramMap":{"book":{"desk":{"ref":"desk"}}}}] }
            ] }""";

    // `big` over the UNSCOPED `prices`, then over the scoped `book` — the same id going from
    // served to refused while a subscriber is attached.
    private static final String BIG_OVER_BOOK = """
            { "tables": [
              { "id":"book","type":"source","source":"s","key":["desk","symbol"],
                "params":[{"id":"desk","column":"desk","type":"string","required":true}],
                "columns":[{"id":"desk","type":"string"},{"id":"symbol","type":"string"},
                           {"id":"qty","type":"int64"}] },
              { "id":"big","type":"virtual","key":["desk","symbol"],
                "params":[{"id":"desk","column":"desk","type":"string","required":true}],
                "pipeline":[{"op":"filter","input":"book","expr":"qty > 100",
                             "paramMap":{"book":{"desk":{"ref":"desk"}}}}] }
            ] }""";

    // A pipeline that touches a scope WITHOUT declaring one: the input is pinned to a literal.
    // Its rows still arrive from every scope the shared store holds (the tap filter is slice 5b).
    private static final String LITERAL_PINNED_OVER_BOOK = """
            { "tables": [
              { "id":"book","type":"source","source":"s","key":["desk","symbol"],
                "params":[{"id":"desk","column":"desk","type":"string","required":true}],
                "columns":[{"id":"desk","type":"string"},{"id":"symbol","type":"string"},
                           {"id":"qty","type":"int64"}] },
              { "id":"pinned","type":"virtual","key":["desk","symbol"],
                "pipeline":[{"op":"filter","input":"book","expr":"qty > 100",
                             "paramMap":{"book":{"desk":{"literal":"eq"}}}}] }
            ] }""";

    // `big` joins a source that is NOT in the base demand, so its presence in the contribution can
    // only have come from the catalog this activation compiled.
    private static final String BIG_OVER_QUOTES = """
            { "tables": [
            %s,
              { "id":"quotes","type":"source","source":"s","key":["symbol"],
                "columns":[{"id":"symbol","type":"string"},{"id":"last","type":"float64"}] },
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 100"},
                            {"op":"join","right":"quotes","on":{"symbol":"symbol"},
                             "select":{"last":"last"}}] }
            ] }""".formatted(PRICES_SOURCE);

    private static final String BIG_OVER_PRICES = """
            { "tables": [
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 100"}] }
            ] }""".formatted(PRICES_SOURCE);

    // Same id, a wider predicate (a different compiled spec) — forces a same-id rebuild.
    private static final String BIG_WIDER = """
            { "tables": [
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 10"}] }
            ] }""".formatted(PRICES_SOURCE);

    // Same id, a narrower output schema ({symbol} instead of {symbol, qty}) — a schema-changing rebuild.
    private static final String BIG_PROJECTED = """
            { "tables": [
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"project","input":"prices","columns":["symbol"]}] }
            ] }""".formatted(PRICES_SOURCE);

    // Same id, same columns/types, different column ORDER — a schema change (order is significant, so a
    // fresh output table is served); pairs with BIG_PROJECT_QTY_SYMBOL to exercise the reorder path.
    private static final String BIG_PROJECT_SYMBOL_QTY = """
            { "tables": [
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"project","input":"prices","columns":["symbol","qty"]}] }
            ] }""".formatted(PRICES_SOURCE);

    private static final String BIG_PROJECT_QTY_SYMBOL = """
            { "tables": [
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"project","input":"prices","columns":["qty","symbol"]}] }
            ] }""".formatted(PRICES_SOURCE);

    // A virtual table over an upstream virtual table (vtable-on-vtable fan-out).
    private static final String BIG_AND_DOUBLED = """
            { "tables": [
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 100"}] },
              { "id":"doubled","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"derive","input":"big",
                  "columns":[{"id":"qty2","type":"int64","expr":"qty * 2"}]}] }
            ] }""".formatted(PRICES_SOURCE);

    /** A SECOND source with `prices`' exact schema, so a re-point changes the sources and not the shape. */
    private static final String MIRROR_SOURCE = """
              { "id":"mirror","type":"source","source":"s","key":["symbol"],
                "columns":[{"id":"symbol","type":"string"},{"id":"qty","type":"int64"}] }""";

    private static final String BIG_OVER_PRICES_WITH_MIRROR = """
            { "tables": [
            %s,
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 100"}] }
            ] }""".formatted(PRICES_SOURCE, MIRROR_SOURCE);

    /** The same id, the same output schema, a DIFFERENT physical source: the #233 re-point. */
    private static final String BIG_OVER_MIRROR = """
            { "tables": [
            %s,
            %s,
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"mirror","expr":"qty > 100"}] }
            ] }""".formatted(PRICES_SOURCE, MIRROR_SOURCE);

    /** Two intermediates over ONE source, narrow and wide, so a re-point can keep the sources fixed. */
    private static final String TOP_OVER_TWO_INTERMEDIATES = """
            { "tables": [
            %1$s,
              { "id":"narrow","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 1000"}] },
              { "id":"wide","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 0"}] },
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"%2$s","expr":"qty > 0"}] }
            ] }""";

    /** `top` unions two ids; whether `a` is a SOURCE or a view over `b` is the kind-change case. */
    private static final String UNION_OVER_A_AND_B = """
            { "tables": [
            %1$s,
              { "id":"b","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 0"}] },
            %2$s,
              { "id":"top","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"union","inputs":["a","b"]}] }
            ] }""";

    /** `a` as a SOURCE of `prices`' exact shape — the first activation. */
    private static final String A_AS_A_SOURCE = """
              { "id":"a","type":"source","source":"s","key":["symbol"],
                "columns":[{"id":"symbol","type":"string"},{"id":"qty","type":"int64"}] }""";

    /** ...and as a VIEW over `b`, which is the second activation's only difference. */
    private static final String A_AS_A_VIEW = """
              { "id":"a","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"b","expr":"qty > 100"}] }""";

    /** The SAME intermediate id, with a predicate that can widen — the round-3 counter-example. */
    private static final String OVER_WIDENING_INTERMEDIATE = """
            { "tables": [
            %1$s,
              { "id":"mid","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > %2$s"}] },
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"mid","expr":"qty > 0"}] }
            ] }""";

    /** An intermediate and the table above it, so a RENAME of the intermediate can be compared. */
    private static final String OVER_INTERMEDIATE = """
            { "tables": [
            %1$s,
              { "id":"%2$s","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"prices","expr":"qty > 0"}] },
              { "id":"big","type":"virtual","key":["symbol"],
                "pipeline":[{"op":"filter","input":"%2$s","expr":"qty > 100"}] }
            ] }""";

    private static final String PRICES_ONLY = """
            { "tables": [ %s ] }""".formatted(PRICES_SOURCE);

    // A virtual table over a source with no registered materialized table — must be skipped, not fail.
    private static final String VTABLE_OVER_GHOST = """
            { "tables": [
              { "id":"ghost","type":"source","source":"s","key":["k"],
                "columns":[{"id":"k","type":"string"}] },
              { "id":"v","type":"virtual","key":["k"],
                "pipeline":[{"op":"filter","input":"ghost","expr":"true"}] }
            ] }""";

    /**
     * A catalog with ANY refused table keeps the served set EXACTLY as it was — it does not activate
     * the compiled subset (#188's review finding).
     *
     * <p>Before per-table isolation a failing table THREW, so this landed in `onActivated`'s catch
     * and the running tables were kept untouched. Recording refusals made `parse` return normally,
     * and reconciling what compiled would apply half a document the publish gate says cannot exist.
     * The two entrants now share one path, so they cannot drift again.
     *
     * <p><strong>The assertion is on a table that does NOT yet exist</strong>, because that is the
     * only thing the two behaviours disagree about. A first attempt asserted that the running `big`
     * survived and the refused table was absent — both true under partial activation too, since
     * `big` compiles and the refused one does not. It passed with the fix reverted. A NEW correct
     * table is the discriminator: keep-previous never serves it, partial activation does.
     *
     * <p>Not reachable through a real publish — {@code validateVirtualTables} refuses such a document
     * on both paths — so this drives {@code onActivated} directly, the only way in.
     */
    @Test
    void aRefusedTableInTheCatalogChangesTheServedSetNotAtAll() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        final VirtualTableService service = new VirtualTableService(tables, (ref, schema) -> { });
        service.onActivated(def(BIG_OVER_PRICES));
        assertTrue(tables.containsKey("big"), "baseline: `big` is served");

        // `big` unchanged, a NEW correct `alsoBig`, and one refused table (a key its pipeline cannot
        // produce).
        service.onActivated(def("""
                { "tables": [
                %s,
                  { "id":"big","type":"virtual","key":["symbol"],
                    "pipeline":[{"op":"filter","input":"prices","expr":"qty > 100"}] },
                  { "id":"alsoBig","type":"virtual","key":["symbol"],
                    "pipeline":[{"op":"filter","input":"prices","expr":"qty > 50"}] },
                  { "id":"refused","type":"virtual","key":["nope"],
                    "pipeline":[{"op":"filter","input":"prices","expr":"qty > 0"}] }
                ] }""".formatted(PRICES_SOURCE)));

        assertTrue(tables.containsKey("big"),
                "a refused sibling must not unserve a table that is running");
        assertFalse(tables.containsKey("alsoBig"),
                "and NOTHING from the refused catalog is activated — not even the part that "
                        + "compiled. This is the assertion that tells keep-previous apart from "
                        + "partial activation.");
        assertFalse(tables.containsKey("refused"), "the refused table itself is certainly not served");
    }

    @Test
    void servesAFilterVirtualTableSeededFromTheSourceTap() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        new VirtualTableService(tables).onActivated(def(BIG_OVER_PRICES));

        assertTrue(tables.containsKey("big"), "the virtual table is served as a TableHandle");
        assertEquals(Set.of(RecordKey.of("AAPL"), RecordKey.of("GOOG")), keys(tables.get("big").table()),
                "seeded from the source tap's snapshot, keeping only qty > 100 (MSFT dropped)");
        // The output schema is announced with the right column types.
        final Map<String, ColumnType> schema = schema(tables.get("big"));
        assertEquals(ColumnType.COLUMN_TYPE_STRING, schema.get("symbol"));
        assertEquals(ColumnType.COLUMN_TYPE_INT64, schema.get("qty"));
    }


    /**
     * ...and when a RUNNING table gains params, its subscribers are dropped, not left frozen.
     *
     * <p>Removing the handle is not enough on its own: a live subscriber holds the detached
     * MaterializedTable and keeps the last rows it saw forever, with no delta and no error — a panel
     * that looks fine and is stale on data whose table no longer exists. The schema-change path has
     * always fenced its subscribers (#45); this way of ceasing to serve had not, and 5a's refusal
     * made it reachable on purpose. The empty schema is the terminal form of that signal.
     */
    @Test
    void aTableThatSTOPSBeingServedDropsItsSubscribers() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        tables.put("book", new TableHandle(new MaterializedTable("book"), List.of()));
        final List<Invalidation> fired = new ArrayList<>();
        final VirtualTableService service = new VirtualTableService(tables,
                (ref, schema) -> fired.add(new Invalidation(ref, schema)));

        service.onActivated(def(BIG_OVER_PRICES));
        assertTrue(tables.containsKey("big"), "served while the definition declares it");
        fired.clear();

        // The id is gone from the definition entirely. (It used to be "the id gains params", which
        // stopped being a way to stop being served the moment 5b started serving scoped tables.)
        service.onActivated(def("""
                { "tables": [
                  { "id":"prices","type":"source","source":"s","key":["symbol"],
                    "columns":[{"id":"symbol","type":"string"},{"id":"qty","type":"int64"}] } ] }"""));

        assertFalse(tables.containsKey("big"), "it stops being served");
        assertEquals(1, fired.size(), "ceasing to serve a table must fence its subscribers");
        assertEquals("big", fired.get(0).ref());
        assertTrue(fired.get(0).schema().isEmpty(),
                "an EMPTY schema differs from any a subscriber captured, so every one is dropped");
    }


    /**
     * A scoped virtual table IS served now, and its handle carries its params — the invariant that
     * replaced slice 5a's blanket refusal (ADR-0035 §5, slice 5b).
     *
     * <p>5a refused to serve one at all, because a handle published WITHOUT params makes
     * `ScopeResolver` take its declares-no-params path: an empty scope, no membership predicate, and
     * every demanded scope reaching every subscriber. The params must therefore arrive in the same
     * `tables.put` that makes the table reachable — attaching them afterwards re-opens exactly the
     * window the refusal existed to close.
     */
    @Test
    void aScopedVirtualTablesHandleCarriesItsParamsInTheSamePutThatServesIt() {
        final MaterializedTable book = new MaterializedTable("book");
        final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
        tables.put("book", new TableHandle(book, List.of(), List.of(DESK_PARAM)));
        new VirtualTableService(tables, (ref, schema) -> { }).onActivated(def(SCOPED_OVER_PRICES));

        final TableHandle served = tables.get("scoped");
        assertNotNull(served, "a scoped virtual table is served from slice 5b");
        assertEquals(List.of("desk"), served.params().stream().map(ScopeParam::id).toList(),
                "...and its handle carries its params, or the resolver applies no predicate at all");
        assertEquals("desk", served.params().get(0).column(),
                "the COLUMN is what the membership predicate narrows on");
    }

    /**
     * A LITERAL-pinned input is filtered at the port: the pipeline never sees a row from a scope the
     * table was not pinned to.
     *
     * <p>One `MaterializedTable` holds every scope anyone demanded — demand is not membership — so
     * without this the pinned table consumes another scope's rows, and its own subscribers have no
     * predicate that would exclude them (the table declares no params, so there is nothing to
     * narrow on). The filter is a `FilterOperator`, not a bare row predicate, because a tap carries
     * `Patch` (changed fields only) and `Delete` (no fields at all).
     */
    @Test
    void aLiteralPinnedInputIsFilteredAtThePort() {
        final MaterializedTable book = new MaterializedTable("book");
        book.apply(desk("eq", "AAPL", 500));
        book.apply(desk("fi", "GOVT", 900));       // another desk's row, in the same store
        final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
        // Registered the way MarketDataBackend does it — WITH its params, because the pin resolves
        // its column through them (a handle without them cannot be pinned at all, and says so).
        tables.put("book", new TableHandle(book, List.of(), List.of(DESK_PARAM)));

        new VirtualTableService(tables, (ref, schema) -> { })
                .onActivated(def(LITERAL_PINNED_OVER_BOOK));

        assertEquals(Set.of(RecordKey.of("eq|AAPL")), keys(tables.get("pinned").table()),
                "only the pinned desk's rows reach a pipeline pinned to that desk");

        // ...and the filter is STATEFUL, so a later Patch that does not mention the pinned column
        // still lands, and a row from the other desk still does not.
        book.apply(new RecordDelta.Patch(RecordKey.of("eq|AAPL"),
                FieldMap.builder().int64("qty", 501).build()));
        book.apply(desk("fi", "CORP", 700));
        assertEquals(Set.of(RecordKey.of("eq|AAPL")), keys(tables.get("pinned").table()),
                "a patch on a passing row keeps it; another desk's new row still never arrives");
        assertEquals(501L, rowOf(tables.get("pinned").table(), RecordKey.of("eq|AAPL")).get("qty"),
                "and the patch was APPLIED — a stateless predicate would have dropped it");
    }

    private static RecordDelta desk(final String deskId, final String symbol, final long qty) {
        return new RecordDelta.Upsert(RecordKey.of(deskId + "|" + symbol), FieldMap.builder()
                .string("desk", deskId).string("symbol", symbol).int64("qty", qty).build());
    }


    /**
     * A pin whose column cannot be resolved must UNSERVE the table, not degrade to no filter.
     *
     * <p>This is the fail-open direction and it was the first version of the code: `pinnedRows`
     * returned null — "nothing is pinned" — whenever the input's handle carried no params to resolve
     * the column through. The table was then served with every scope in its input's store flowing
     * through it, and its own subscribers had nothing to narrow on because a literal-pinned table
     * declares no params. A pin that cannot be enforced is worse than one that was never written.
     */
    @Test
    void aPinWhoseColumnCannotBeResolvedUnservesTheTable() {
        final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
        // Registered WITHOUT its params, so `desk` has no column to narrow on.
        tables.put("book", new TableHandle(new MaterializedTable("book"), List.of()));

        new VirtualTableService(tables, (ref, schema) -> { })
                .onActivated(def(LITERAL_PINNED_OVER_BOOK));

        assertFalse(tables.containsKey("pinned"),
                "a pin that cannot be enforced unserves the table rather than serving it unpinned");
    }


    /**
     * The generation changes at BOTH EDGES of the window in which handles are mutated (Codex, !395).
     *
     * <p>A retained id stays in `tables` until its fresh handle replaces it, so a subscribe racing a
     * rebuild can resolve the OLD handle — including one from before the table had params, which is
     * the fail-open case slice 5a refused to serve for. Bumping only AFTER the rebuild leaves that
     * subscribe holding a generation still current when it commits, so the check passes and the
     * stale binding is installed. With both edges, a subscribe overlapping any part of the window
     * sees a different generation at commit than it captured, whichever side it began on.
     */
    /**
     * A RE-POINT gets a fresh output table, so no row from the new sources reaches the old subscribers.
     *
     * <p>Reuse keeps live subscribers attached and converges them with the reseed diff — which on a
     * re-point means delivering rows from the NEW physical sources to subscriptions admitted against the
     * OLD ones, into their conflation buffers, where a flush can send them before the post-activation
     * re-authorization has even been dispatched. A fresh table is the structural answer rather than a
     * timing one: the old subscribers are detached, and the fence that follows tells them to re-subscribe.
     *
     * <p>The announced schema must be EMPTY here. The per-session check drops a subscription whose
     * captured schema differs from the announced one, and on a re-point the schema is unchanged — so
     * announcing it would drop nobody and leave every subscriber stalled on a dead table.
     */
    @Test
    void aRePointAtDifferentSOURCESReplacesTheOutputTableAndFencesEverySubscriber() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices(), mirror());
        final Map<String, Map<String, FieldType>> fenced = new LinkedHashMap<>();
        final VirtualTableService service = new VirtualTableService(tables, fenced::put);

        service.onActivated(def(BIG_OVER_PRICES_WITH_MIRROR));
        final MaterializedTable first = tables.get("big").table();
        fenced.clear();

        service.onActivated(def(BIG_OVER_MIRROR));

        assertNotSame(first, tables.get("big").table(),
                "a re-point must NOT reuse the table its old subscribers are attached to");
        assertEquals(Map.of(), fenced.get("big"),
                "and it fences every subscriber of that id — the empty-schema convention, because the"
                        + " output schema is unchanged and a schema compare would drop nobody");
    }

    /**
     * Re-pointing at a different DECLARED table over the same physical source replaces the table too.
     *
     * <p>A draft compared the physical closure, so this case reused the table, on the argument that the
     * same sources reach "no row the subscriber was not already receiving". That is false, and this is
     * the counter-example: an intermediate can WIDEN the predicate, so the table above shows rows it
     * never showed — which is precisely what an author who gates the wider table is withholding.
     */
    @Test
    void aRePointAtAWiderIntermediateOverTheSameSourceAlsoReplacesTheTable() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final Map<String, Map<String, FieldType>> fenced = new LinkedHashMap<>();
        final VirtualTableService service = new VirtualTableService(tables, fenced::put);

        service.onActivated(def(TOP_OVER_TWO_INTERMEDIATES.formatted(PRICES_SOURCE, "narrow")));
        final MaterializedTable first = tables.get("big").table();
        fenced.clear();

        service.onActivated(def(TOP_OVER_TWO_INTERMEDIATES.formatted(PRICES_SOURCE, "wide")));

        assertNotSame(first, tables.get("big").table(),
                "the same physical source is not the same INPUT SET, and the rows differ");
        assertEquals(Map.of(), fenced.get("big"), "so its subscribers are fenced");
    }

    /**
     * An intermediate that WIDENS under its own id replaces the table above it too (#233, round 3).
     *
     * <p>The input SET is identical here — `big` reads `mid` reads `prices`, before and after — so a rule
     * comparing ids alone reuses the table, and the reseed then delivers `mid`'s newly admitted rows to
     * `big`'s existing subscribers. Which is the disclosure, because the wider form is what an author
     * would be gating. So the comparison is over what each closure member COMPILES TO as well.
     */
    @Test
    void anIntermediateThatWidensUnderItsOwnIdAlsoReplacesTheTableAbove() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final Map<String, Map<String, FieldType>> fenced = new LinkedHashMap<>();
        final VirtualTableService service = new VirtualTableService(tables, fenced::put);

        service.onActivated(def(OVER_WIDENING_INTERMEDIATE.formatted(PRICES_SOURCE, "1000")));
        final MaterializedTable first = tables.get("big").table();
        fenced.clear();

        service.onActivated(def(OVER_WIDENING_INTERMEDIATE.formatted(PRICES_SOURCE, "0")));

        assertNotSame(first, tables.get("big").table(),
                "the same input IDS are not the same input pipeline — `mid` admits more rows now");
        assertEquals(Map.of(), fenced.get("big"), "so `big`'s subscribers are fenced");
    }

    /**
     * An id that changes KIND under a stable closure replaces the table above it (#233, round 4).
     *
     * <p>`top = union(a, b)` reads `{a, b}` whether `a` is a source or a view over `b`, so the closure
     * SET is identical and the compiled-spec comparison is what has to notice — and it only does if a
     * member present in one activation's compiled map and absent from the other's counts as moved. A
     * draft answered false for both one-null shapes, which left this the last door open: the reseed
     * would then deliver whatever the new `a` admits to `top`'s existing subscribers.
     */
    @Test
    void anInputThatChangesKINDUnderAStableClosureAlsoReplacesTheTableAbove() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        tables.put("a", new TableHandle(new MaterializedTable("a"), List.of()));
        final Map<String, Map<String, FieldType>> fenced = new LinkedHashMap<>();
        final VirtualTableService service = new VirtualTableService(tables, fenced::put);

        service.onActivated(def(UNION_OVER_A_AND_B.formatted(PRICES_SOURCE, A_AS_A_SOURCE)));
        final MaterializedTable first = tables.get("top").table();
        assertNotNull(first, "`top` is served with `a` as a SOURCE");
        fenced.clear();

        service.onActivated(def(UNION_OVER_A_AND_B.formatted(PRICES_SOURCE, A_AS_A_VIEW)));

        assertNotSame(first, tables.get("top").table(),
                "`a` is a view now, so what `top` serves changed although its closure did not");
        assertEquals(Map.of(), fenced.get("top"), "so `top`'s subscribers are fenced");
    }

    /**
     * A RENAME fences too, and that cost is the deliberate one.
     *
     * <p>`renamingAnIntermediateIsNotAContractChange` exists to stop a cosmetic edit dropping every
     * subscriber of the table above, and it still governs the seam it was written for — the contract
     * comparison, which this does not touch. Here the rename changes the set this table READS, and
     * telling that apart from a re-point needs the inputs' REQUIREMENTS, which live in the authorizer's
     * index; making the containment of a disclosure conditional on cross-component ordering is the worse
     * trade. So this is asserted rather than left to be discovered: one extra re-subscribe, on a
     * republish, and nothing republishes in production.
     */
    @Test
    void renamingAnIntermediateFencesTheTableAboveToo() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final Map<String, Map<String, FieldType>> fenced = new LinkedHashMap<>();
        final VirtualTableService service = new VirtualTableService(tables, fenced::put);

        service.onActivated(def(OVER_INTERMEDIATE.formatted(PRICES_SOURCE, "mid")));
        final MaterializedTable first = tables.get("big").table();
        fenced.clear();

        service.onActivated(def(OVER_INTERMEDIATE.formatted(PRICES_SOURCE, "middle")));

        assertNotSame(first, tables.get("big").table(), "the input set is spelled differently");
        assertEquals(Map.of(), fenced.get("big"), "so `big`'s subscribers re-subscribe");
    }

    @Test
    void theGenerationChangesAtBothEdgesOfARebuild() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final VirtualTableService service = new VirtualTableService(tables, (ref, schema) -> { });

        service.onActivated(def(BIG_OVER_PRICES));
        final long afterFirst = service.generation();

        service.onActivated(def(BIG_PROJECTED));           // a rebuild: schema changes
        assertTrue(service.generation() >= afterFirst + 2,
                "a rebuild moves the generation twice — once opening the window, once closing it;"
                        + " was " + afterFirst + " then " + service.generation());

        // ...and it is a SEQLOCK, not just a counter: EVEN when the handles are settled. A plain
        // counter was not enough, because a subscribe STARTING INSIDE the window captures the
        // opened value, reads a handle still being replaced, and commits before the closing bump —
        // same value, check passes. Only the parity makes that value un-committable.
        assertEquals(0, afterFirst % 2, "settled between activations: " + afterFirst);
        assertEquals(0, service.generation() % 2, "settled after: " + service.generation());
    }

    /**
     * ...and a contract recomputation happens even when the compiled set is UNCHANGED.
     *
     * <p>`unchanged(desired)` returned before the contract was recomputed, so a change reaching the
     * contract from anywhere other than `Compiled` — a target's own declaration — left the old one
     * standing, and `refuse()` kept accepting values the target no longer permits.
     */
    @Test
    void anUnchangedCompiledSetStillRepublishesTheContract() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final VirtualTableService service = new VirtualTableService(tables, (ref, schema) -> { });

        service.onActivated(def(BIG_OVER_PRICES));
        final VirtualScopeContract first = service.contract();
        final long before = service.generation();
        service.onActivated(def(BIG_OVER_PRICES));         // byte-identical: no rebuild

        assertNotSame(first, service.contract(),
                "the contract is recomputed even when nothing about the pipelines changed");
        // ...and that replacement gets its own pair of seqlock edges. It mutates no handle, but a
        // reader spanning it read one contract and would commit under another, which is the same
        // staleness the rebuild path opens a window for.
        assertTrue(service.generation() >= before + 2,
                "replacing the contract is a window too: " + before + " then " + service.generation());
        assertEquals(0, service.generation() % 2, "and it closes: " + service.generation());
    }


    /**
     * The seqlock closes even when the rebuild THROWS.
     *
     * <p>A parity invariant with a path that can skip its closing edge is worse than no invariant:
     * the counter stays odd, `settledAt` is false forever, and every subscription from then on — to
     * any table, scoped or not — is refused. The window is therefore closed in a `finally`.
     */
    @Test
    void theSeqlockClosesEvenWhenAnActivationThrows() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final VirtualTableService service = new VirtualTableService(tables, (ref, schema) -> {
            throw new IllegalStateException("invalidator blew up");
        });

        service.onActivated(def(BIG_OVER_PRICES));
        final long settled = service.generation();
        assertEquals(0, settled % 2, "settled after a clean activation: " + settled);

        // A schema-changing rebuild, whose invalidation throws on the way through.
        try {
            service.onActivated(def(BIG_PROJECTED));
        } catch (final RuntimeException expected) {
            // whether it escapes or is swallowed, the parity must not be left open
        }
        assertEquals(0, service.generation() % 2,
                "the window closed despite the throw: " + service.generation());
    }

    /** ...and an UNSCOPED virtual table over the same kind of source still is. */
    @Test
    void aVirtualTableThatDeclaresNoParamsIsUnaffected() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        new VirtualTableService(tables).onActivated(def(BIG_OVER_PRICES));

        assertTrue(tables.containsKey("big"), "the refusal is about params, not about being virtual");
    }


    /**
     * ONE activation both SERVES and contributes DEMAND — the invariant slice 5b's snapshot exists
     * for (ADR-0035 §5).
     *
     * <p>They were two metadata listeners, each parsing the same document independently, and that is
     * the drift shape this issue has paid for repeatedly: a handle could exist while the demand
     * contribution described a different set of tables, and every rule about ordering windows had to
     * be remembered rather than being a property of the code. Splitting them again — or letting
     * either half fail to run — fails here.
     */
    @Test
    void oneActivationBothServesAndContributesDemand() {
        final List<Set<String>> published = new ArrayList<>();
        final DemandCoordinator coordinator = new DemandCoordinator(
                new DemandPublisher() {
                    @Override
                    public void demand(final Set<String> tableIds) {
                        published.add(tableIds);
                    }

                    @Override
                    public void demandScopes(final Set<TableScope> scopes) {
                        published.add(scopes.stream().map(TableScope::tableId)
                                .collect(java.util.stream.Collectors.toSet()));
                    }

                    @Override
                    public void close() {
                    }
                },
                scopes -> { },   // no store handover: this case asserts the published demand
                new ScheduledThreadPoolExecutor(1) {
                    @Override
                    public ScheduledFuture<?> schedule(final Runnable command, final long delay,
                            final TimeUnit unit) {
                        command.run();
                        return super.schedule(() -> { }, 0, unit);
                    }
                });
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        tables.put("quotes", new TableHandle(new MaterializedTable("quotes"), List.of()));

        // The base demand is `prices` alone; `quotes` is reachable ONLY through the virtual table's
        // closure. Asserting on `quotes` is what makes this test about the shared parse — an
        // assertion on `prices` would pass on the base demand even if the catalog were never read.
        new VirtualTableService(tables, (ref, schema) -> { }, coordinator,
                Set.of("prices"), Set.of()).onActivated(def(BIG_OVER_QUOTES));

        assertTrue(tables.containsKey("big"), "the same activation must SERVE");
        assertEquals(1, published.size(), "...and must contribute demand exactly once");
        assertTrue(published.get(0).contains("quotes"),
                "...from the SAME catalog it served from — `quotes` is in the demand only because"
                        + " the virtual table's closure reaches it: " + published);
    }

    @Test
    void mapsABytesColumnToColumnTypeBytesInTheServedSchema() {
        final MaterializedTable blobs = new MaterializedTable("blobs");
        final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
        tables.put("blobs", new TableHandle(blobs, List.of()));
        new VirtualTableService(tables).onActivated(def(PROJECT_KEEPS_BYTES));

        assertEquals(ColumnType.COLUMN_TYPE_BYTES, schema(tables.get("kept")).get("blob"),
                "a bytes output column is announced as COLUMN_TYPE_BYTES (not UNSPECIFIED)");
    }

    @Test
    void deliversLiveSourceDeltasToTheVirtualTableThroughTheTap() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        new VirtualTableService(tables).onActivated(def(BIG_OVER_PRICES));
        final MaterializedTable big = tables.get("big").table();

        prices.apply(upsert("TSLA", 300));           // a new passing row flows in via the tap
        prices.apply(upsert("MSFT", 500));           // MSFT now passes the predicate
        prices.apply(upsert("AAPL", 5));             // AAPL drops below the predicate

        assertEquals(Set.of(RecordKey.of("GOOG"), RecordKey.of("TSLA"), RecordKey.of("MSFT")), keys(big),
                "the live source deltas re-filtered the virtual table through the tap");
    }

    @Test
    void fansOutAVirtualTableOverAnUpstreamVirtualTable() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        new VirtualTableService(tables).onActivated(def(BIG_AND_DOUBLED));

        assertTrue(tables.containsKey("big") && tables.containsKey("doubled"), "both tables in the DAG run");
        assertEquals(keys(tables.get("big").table()), keys(tables.get("doubled").table()),
                "the downstream derive taps the upstream's OUTPUT table (1:1)");
        assertEquals(ColumnType.COLUMN_TYPE_INT64, schema(tables.get("doubled")).get("qty2"),
                "the derived column is in the downstream output schema");

        prices.apply(upsert("TSLA", 300));           // propagates prices → big → doubled
        assertTrue(keys(tables.get("doubled").table()).contains(RecordKey.of("TSLA")),
                "a source delta propagates through the whole virtual-table chain");
    }

    @Test
    void aSameIdRebuildReusesTheOutputTableSoSubscribersAreNotStranded() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        final VirtualTableService service = new VirtualTableService(tables);
        service.onActivated(def(BIG_OVER_PRICES));
        final MaterializedTable output = tables.get("big").table();

        // A live subscriber (as SwpEndpoint would hold) attached BEFORE the rebuild.
        final List<RecordDelta> received = new ArrayList<>();
        final AutoCloseable subscription = output.tap(received::add);
        received.clear();

        service.onActivated(def(BIG_WIDER));         // same id, a different compiled spec → rebuild

        assertSame(output, tables.get("big").table(), "the rebuild REUSES the same output table object");
        assertFalse(received.isEmpty(), "the pre-existing subscriber still received the rebuild's re-seed");
        assertTrue(received.stream().noneMatch(d -> d instanceof RecordDelta.Clear),
                "the atomic reseed delivers a minimal diff, not a Clear-then-resnapshot");
        assertEquals(Set.of(RecordKey.of("AAPL"), RecordKey.of("MSFT"), RecordKey.of("GOOG")), keys(output),
                "the reused table now holds the wider predicate's rows");
        closeQuietly(subscription);
    }

    @Test
    void aSchemaChangingRebuildServesAFreshOutputTableSoStaleSchemaRowsAreNotDelivered() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        final VirtualTableService service = new VirtualTableService(tables);
        service.onActivated(def(BIG_OVER_PRICES));       // output schema {symbol, qty}
        final MaterializedTable before = tables.get("big").table();

        service.onActivated(def(BIG_PROJECTED));         // same id, output schema {symbol} — schema changed

        assertNotSame(before, tables.get("big").table(),
                "a schema-changing rebuild serves a FRESH output table, not the reused stale-schema one");
        assertEquals(List.of("symbol"), List.copyOf(schema(tables.get("big")).keySet()),
                "the new (narrower) schema is announced to new subscribers");
    }

    @Test
    void firesTheSchemaChangeInvalidatorWithTheNewSchemaOnASchemaChangingRebuild() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final List<Invalidation> fired = new ArrayList<>();
        final VirtualTableService service = new VirtualTableService(tables,
                (ref, schema) -> fired.add(new Invalidation(ref, schema)));

        service.onActivated(def(BIG_OVER_PRICES));       // initial build (retained == null) — not a change
        assertTrue(fired.isEmpty(), "the initial build of a virtual table is not a schema change");

        service.onActivated(def(BIG_PROJECTED));         // output schema {symbol, qty} → {symbol}

        assertEquals(1, fired.size(), "a schema-changing rebuild fires the invalidator exactly once");
        assertEquals("big", fired.get(0).ref(), "the invalidation names the changed virtual table");
        assertEquals(List.of("symbol"), List.copyOf(fired.get(0).schema().keySet()),
                "the invalidation carries the NEW output schema (so live subscribers can compare + re-subscribe)");
    }

    @Test
    void firesTheSchemaChangeInvalidatorOnAPureColumnReorder() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final List<Invalidation> fired = new ArrayList<>();
        final VirtualTableService service = new VirtualTableService(tables,
                (ref, schema) -> fired.add(new Invalidation(ref, schema)));

        service.onActivated(def(BIG_PROJECT_SYMBOL_QTY));   // output [symbol, qty]
        final MaterializedTable before = tables.get("big").table();

        service.onActivated(def(BIG_PROJECT_QTY_SYMBOL));    // SAME columns/types, reordered → [qty, symbol]

        assertNotSame(before, tables.get("big").table(),
                "a pure column reorder is a schema change — a FRESH output table, not a reuse");
        assertEquals(1, fired.size(), "the reorder fires the schema-change invalidator exactly once");
        assertEquals(List.of("qty", "symbol"), List.copyOf(fired.get(0).schema().keySet()),
                "the invalidation carries the NEW column order (so an order-sensitive compare drops stale subs)");
    }

    @Test
    void doesNotFireTheSchemaChangeInvalidatorWhenTheOutputSchemaIsUnchanged() {
        final Map<String, TableHandle> tables = tablesWith(seededPrices());
        final List<Invalidation> fired = new ArrayList<>();
        final VirtualTableService service = new VirtualTableService(tables,
                (ref, schema) -> fired.add(new Invalidation(ref, schema)));

        service.onActivated(def(BIG_OVER_PRICES));       // output schema {symbol, qty}
        service.onActivated(def(BIG_WIDER));             // same schema {symbol, qty}, a wider predicate

        assertTrue(fired.isEmpty(), "a same-schema rebuild REUSES the table (subscribers converge) — no invalidation");
    }

    @Test
    void tearsDownAVirtualTableWhenItIsUndefined() {
        final MaterializedTable prices = seededPrices();
        final Map<String, TableHandle> tables = tablesWith(prices);
        final VirtualTableService service = new VirtualTableService(tables);
        service.onActivated(def(BIG_OVER_PRICES));
        assertTrue(tables.containsKey("big"));

        service.onActivated(def(PRICES_ONLY));       // republish without the virtual table

        assertFalse(tables.containsKey("big"), "the undefined virtual table is torn down + unserved");
        assertTrue(tables.containsKey("prices"), "the source table is untouched");
        prices.apply(upsert("TSLA", 300));           // its tap was detached — no throw, source keeps flowing
        assertEquals(4, prices.size());
    }

    @Test
    void skipsAVirtualTableWhoseInputHasNoMaterializedTable() {
        final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
        new VirtualTableService(tables).onActivated(def(VTABLE_OVER_GHOST));

        assertFalse(tables.containsKey("v"), "a virtual table over an un-materialized source is skipped");
    }

    /** A captured schema-change invalidation: the changed virtual table's ref + its new output schema. */
    private record Invalidation(String ref, Map<String, FieldType> schema) {
    }

    private static MaterializedTable seededPrices() {
        final MaterializedTable prices = new MaterializedTable("prices");
        prices.apply(upsert("AAPL", 150));
        prices.apply(upsert("MSFT", 50));
        prices.apply(upsert("GOOG", 200));
        return prices;
    }

    private static Map<String, TableHandle> tablesWith(final MaterializedTable prices) {
        final Map<String, TableHandle> tables = new ConcurrentHashMap<>();
        tables.put("prices", new TableHandle(prices, List.of()));
        return tables;
    }

    /** `prices` plus a second source of the SAME shape, for the re-point case (#233). */
    private static Map<String, TableHandle> tablesWith(final MaterializedTable prices,
            final MaterializedTable mirror) {
        final Map<String, TableHandle> tables = tablesWith(prices);
        tables.put("mirror", new TableHandle(mirror, List.of()));
        return tables;
    }

    private static MaterializedTable mirror() {
        final MaterializedTable mirror = new MaterializedTable("mirror");
        mirror.apply(upsert("TSLA", 400));
        return mirror;
    }

    private static RecordDelta upsert(final String symbol, final long qty) {
        return new RecordDelta.Upsert(RecordKey.of(symbol),
                FieldMap.builder().string("symbol", symbol).int64("qty", qty).build());
    }

    private static AppDefinition def(final String json) {
        return new AppDefinition("app", "1", "etag", json);
    }

    /** The keys currently held by {@code table}, read via a throwaway tap of its snapshot. */
    /** The current row for {@code key}, read the same way {@link #keys} reads the snapshot. */
    private static FieldMap rowOf(final MaterializedTable table, final RecordKey key) {
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        final AutoCloseable closer = table.tap(delta -> {
            if (delta instanceof RecordDelta.Upsert upsert) {
                rows.put(upsert.key(), upsert.fields());
            }
        });
        try {
            closer.close();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
        return rows.get(key);
    }

    private static Set<RecordKey> keys(final MaterializedTable table) {
        final Set<RecordKey> keys = new LinkedHashSet<>();
        // tap() replays the current snapshot synchronously, so keys is fully populated when it returns.
        final AutoCloseable closer = table.tap(delta -> {
            if (delta instanceof RecordDelta.Upsert upsert) {
                keys.add(upsert.key());
            } else if (delta instanceof RecordDelta.Delete delete) {
                keys.remove(delete.key());
            } else if (delta instanceof RecordDelta.Clear) {
                keys.clear();
            }
        });
        closeQuietly(closer);
        return keys;
    }

    private static Map<String, ColumnType> schema(final TableHandle handle) {
        final Map<String, ColumnType> byId = new LinkedHashMap<>();
        for (final ColumnSchema column : handle.schema()) {
            byId.put(column.getId(), column.getType());
        }
        return byId;
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (final Exception ignored) {
            // best effort
        }
    }
}
