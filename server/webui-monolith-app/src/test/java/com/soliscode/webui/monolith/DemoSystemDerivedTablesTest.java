/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.ColumnType;
import com.soliscode.webui.view.vtable.OperatorPipeline;
import com.soliscode.webui.view.vtable.VirtualTablePipelineFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The #136 substitution, pinned against the BUNDLED {@code demo-system.json}: {@code cpu} and
 * {@code memory} — the tables the charts and gauges bind — are now virtual, derived from the
 * plugin's history tables with {@code groupBy} + {@code last(of: X, by: sampleTime)}. This drives
 * the real compiled pipelines with the rows {@code SystemInfoPlugin} actually emits and asserts they
 * reproduce what the old source tables published, which is the whole claim of the server slice.
 *
 * <p>Three things only this altitude can check. The announced <b>schema</b> is the old one, column
 * for column and type for type (a `timestamp` {@code sampleTime} is what makes the client's #111
 * runtime axis fallback fire, since a virtual table declares no columns to resolve against). The
 * <b>ordering is by {@code sampleTime}, not arrival</b> — the reason {@code by} is required rather
 * than optional, since a reseed replays in an arbitrary order. And a group <b>deletes when its last
 * member drains</b>, which is what makes retention and a vanished core behave like today's deletes.
 */
class DemoSystemDerivedTablesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final VirtualTableCatalog catalog = parseBundledDemoSystem();
    private final List<RecordDelta> emitted = new ArrayList<>();

    // ---- the served set ----

    @Test
    void theHistoryTablesAreServedAndTheDerivedOnesDropOutOfTheBusFedSet() {
        // Nothing declares this: ServedSourceTables derives the bus-fed set from `type`, so a table
        // that became virtual leaves it on its own (and VirtualTableService picks it up instead).
        // Pinned against the REAL bundled file, since that is what the claim is about.
        final ServedSourceTables served = ServedSourceTables.derive(
                new AppDefinition("demo-system", "1.0.0", "etag", bundledDemoSystemJson()), "monolith");

        assertEquals(List.of("processes", "threads", "cpu-history", "memory-history", "files"),
                List.copyOf(served.tables().keySet()));
        // `files` joins them in slice 7 — a source table like any other from this derivation's point of
        // view, which is the point: being PULL and being SCOPED are properties of a table, not a
        // different kind of membership in the bus-fed set.
        // `threads` is served like any other source table, and is the only one that declares a SCOPE
        // (ADR-0035). Asserted here because "served" and "demandable unscoped" stopped being the same
        // thing: a parameterised table is served but is never demanded whole.
        assertEquals(List.of("pid"),
                served.paramsOf("threads").stream().map(ScopeParam::id).toList());
        assertEquals(List.of(), served.paramsOf("processes"),
                "an unparameterised table declares none, which is every table before this");
        assertEquals(List.of("sampleId", "core", "percent", "sampleTime"),
                served.tables().get("cpu-history").stream().map(ColumnSchema::getId).toList());
        assertEquals(ColumnType.COLUMN_TYPE_TIMESTAMP,
                served.tables().get("cpu-history").get(3).getType());
    }

    // ---- cpu ----

    @Test
    void derivedCpuAnnouncesTheColumnsAndTypesTheSourceTableUsedTo() {
        assertEquals(Map.of("core", FieldType.STRING, "percent", FieldType.FLOAT64,
                        "sampleTime", FieldType.TIMESTAMP),
                catalog.virtualTables().get("cpu").outputSchema());
        assertEquals(List.of("core", "percent", "sampleTime"),
                List.copyOf(catalog.virtualTables().get("cpu").outputSchema().keySet()),
                "declaration order is the announced SUBSCRIBED order — the aggregates are declared "
                        + "percent-then-sampleTime to reproduce it exactly");
        assertEquals(List.of("core"), catalog.virtualTables().get("cpu").key());
    }

    @Test
    void eachCoreCollapsesToItsLatestSampleAsTheGaugeAndChartExpect() {
        final OperatorPipeline cpu = pipeline("cpu");

        cpu.apply("cpu-history", cpuSample("total", 1_000_000L, 10.0));
        cpu.apply("cpu-history", cpuSample("cpu0", 1_000_000L, 20.0));
        cpu.apply("cpu-history", cpuSample("total", 2_000_000L, 30.0));

        // One row per core, keyed by the aggregate's composite encoding of the group value — the
        // record key is type-tagged now (`s5:total`), which the chart's seriesKey does not read.
        assertEquals(30.0, upsertAt("s5:total").getDouble("percent"));
        assertEquals(2_000_000L, upsertAt("s5:total").getLong("sampleTime"), "the x the chart plots");
        assertEquals("total", upsertAt("s5:total").getString("core"), "the seriesKey / legend value");
        assertEquals(20.0, upsertAt("s4:cpu0").getDouble("percent"));
    }

    @Test
    void anOutOfOrderArrivalDoesNotWinItIsOrderedBySampleTime() {
        final OperatorPipeline cpu = pipeline("cpu");

        cpu.apply("cpu-history", cpuSample("total", 2_000_000L, 30.0));
        // Arrives LAST, but is an older sample: a reseed replays in an arbitrary order, so an
        // arrival-ordered `last` would hand the dial this one.
        cpu.apply("cpu-history", cpuSample("total", 1_000_000L, 10.0));

        assertEquals(30.0, upsertAt("s5:total").getDouble("percent"));
        assertEquals(2_000_000L, upsertAt("s5:total").getLong("sampleTime"));
    }

    @Test
    void aCoreWhoseHistoryDrainsIsDeletedNotFrozenAtItsLastReading() {
        final OperatorPipeline cpu = pipeline("cpu");
        cpu.apply("cpu-history", cpuSample("cpu0", 1_000_000L, 20.0));
        cpu.apply("cpu-history", cpuSample("cpu0", 2_000_000L, 25.0));

        // Retention ages the older row out first: the group still has a member, so it stays.
        cpu.apply("cpu-history", new RecordDelta.Delete(RecordKey.of("cpu0@1000000")));
        assertInstanceOf(RecordDelta.Upsert.class, emitted.get(emitted.size() - 1));
        assertEquals(25.0, upsertAt("s4:cpu0").getDouble("percent"));

        // The vanished-core pass then removes the rest — and the derived row goes with it, exactly
        // as the old per-core source table's delete did.
        cpu.apply("cpu-history", new RecordDelta.Delete(RecordKey.of("cpu0@2000000")));
        assertEquals(new RecordDelta.Delete(RecordKey.of("s4:cpu0")), emitted.get(emitted.size() - 1));
    }

    // ---- memory ----

    @Test
    void derivedMemoryAnnouncesTheColumnsAndTypesTheSourceTableUsedTo() {
        final Map<String, FieldType> expected = new LinkedHashMap<>();
        expected.put("id", FieldType.STRING);
        expected.put("totalBytes", FieldType.INT64);
        expected.put("usedBytes", FieldType.INT64);
        expected.put("availableBytes", FieldType.INT64);
        expected.put("usedPercent", FieldType.FLOAT64);
        expected.put("sampleTime", FieldType.TIMESTAMP);
        assertEquals(expected, catalog.virtualTables().get("memory").outputSchema());
        assertEquals(List.copyOf(expected.keySet()),
                List.copyOf(catalog.virtualTables().get("memory").outputSchema().keySet()));
        assertEquals(List.of("id"), catalog.virtualTables().get("memory").key(),
                "`id` still carries the POOL name — the memory gauge derives its filter column from it");
    }

    @Test
    void eachPoolCollapsesToItsLatestSampleAndDeletesWhenDrained() {
        final OperatorPipeline memory = pipeline("memory");

        memory.apply("memory-history", memorySample("physical", 1_000_000L, 1_000L, 400L));
        memory.apply("memory-history", memorySample("swap", 1_000_000L, 500L, 500L));
        memory.apply("memory-history", memorySample("physical", 2_000_000L, 1_000L, 300L));

        final FieldMap physical = upsertAt("s8:physical");
        assertEquals(700L, physical.getLong("usedBytes"));
        assertEquals(300L, physical.getLong("availableBytes"));
        assertEquals(1_000L, physical.getLong("totalBytes"));
        assertEquals(70.0, physical.getDouble("usedPercent"), "the gauge's bound column (#123)");
        assertEquals(2_000_000L, physical.getLong("sampleTime"));
        assertEquals("physical", physical.getString("id"));
        assertEquals(0.0, upsertAt("s4:swap").getDouble("usedPercent"),
                "a zero-used pool still reads 0, never absent");

        memory.apply("memory-history", new RecordDelta.Delete(RecordKey.of("swap@1000000")));
        assertEquals(new RecordDelta.Delete(RecordKey.of("s4:swap")), emitted.get(emitted.size() - 1),
                "a pool that goes away on a swapless host vanishes at once, as it does today");
    }

    // ---- harness ----

    /** Compile one bundled virtual table into a runnable pipeline emitting into {@link #emitted}. */
    private OperatorPipeline pipeline(final String tableId) {
        final VirtualTableCatalog.Compiled compiled = catalog.virtualTables().get(tableId);
        assertNotNull(compiled, () -> "the bundled demo-system.json declares no virtual '" + tableId + "'");
        final Map<String, Map<String, FieldType>> inputs = new LinkedHashMap<>();
        for (final String input : compiled.immediateInputs()) {
            inputs.put(input, catalog.sourceSchemas().get(input));
        }
        return VirtualTablePipelineFactory.build(compiled.spec(), inputs, emitted::add);
    }

    /** The last full row emitted at {@code key} — the derived table's current value for that group. */
    private FieldMap upsertAt(final String key) {
        for (int i = emitted.size() - 1; i >= 0; i--) {
            if (emitted.get(i) instanceof RecordDelta.Upsert upsert
                    && upsert.key().equals(RecordKey.of(key))) {
                return upsert.fields();
            }
        }
        throw new AssertionError("no upsert emitted at " + key + "; emitted=" + emitted);
    }

    /** A {@code cpu-history} row exactly as {@code SystemInfoPlugin} writes it. */
    private static RecordDelta cpuSample(final String core, final long sampleTime, final double percent) {
        return new RecordDelta.Upsert(RecordKey.of(core + "@" + sampleTime), FieldMap.builder()
                .string("sampleId", core + "@" + sampleTime)
                .string("core", core)
                .float64("percent", percent)
                .int64("sampleTime", sampleTime)
                .build());
    }

    /** A {@code memory-history} row exactly as {@code SystemInfoPlugin} writes it. */
    private static RecordDelta memorySample(final String id, final long sampleTime, final long total,
            final long available) {
        final long used = total - available;
        return new RecordDelta.Upsert(RecordKey.of(id + "@" + sampleTime), FieldMap.builder()
                .string("sampleId", id + "@" + sampleTime)
                .string("id", id)
                .int64("totalBytes", total)
                .int64("usedBytes", used)
                .int64("availableBytes", available)
                .float64("usedPercent", total <= 0 ? 0.0 : used * 100.0 / total)
                .int64("sampleTime", sampleTime)
                .build());
    }

    private static VirtualTableCatalog parseBundledDemoSystem() {
        try {
            return VirtualTableSpecParser.parse(MAPPER.readTree(bundledDemoSystemJson()));
        } catch (final IOException e) {
            throw new AssertionError("could not parse the bundled demo-system definition", e);
        }
    }

    private static String bundledDemoSystemJson() {
        try (InputStream in = DemoSystemDerivedTablesTest.class
                .getResourceAsStream("/metadata/demo-system.json")) {
            assertNotNull(in, "missing bundled resource: /metadata/demo-system.json");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new AssertionError("could not read the bundled demo-system definition", e);
        }
    }
}
