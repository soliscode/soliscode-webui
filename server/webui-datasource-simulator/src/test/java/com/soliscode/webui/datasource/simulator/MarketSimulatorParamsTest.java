/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * What the simulator's order prefill actually ANSWERS (ADR-0029 §7).
 *
 * <p>The action TCK pins the shape of an answer — non-null, coherent, repeatable, immutable — which
 * every constant answer also satisfies: the whole method body could be replaced with
 * {@code ActionParams.of(Map.of("qty", 1L), Map.of())} and the TCK would stay green. These are the
 * four behaviours the javadoc claims, and the reason the plugin is worth having at all.
 */
class MarketSimulatorParamsTest {

    private static final String PRICES = "prices";

    private MarketSimulatorPlugin plugin;

    private VirtualThreadScheduler scheduler;

    @BeforeEach
    void start() {
        plugin = new MarketSimulatorPlugin();
        scheduler = new VirtualThreadScheduler();
        plugin.init(new SimplePluginContext("sim",
                Map.of("instrumentCount", "8", "ticksPerSecond", "1"), scheduler));
        plugin.start();
    }

    @AfterEach
    void stop() {
        try {
            plugin.stop();
        } finally {
            scheduler.close();
        }
    }

    /** The host subscribing the plugin to a table is how it learns that table's key columns. */
    private void serve(final String tableId, final String keyColumn) {
        plugin.subscribe(TableSpec.of(tableId, List.of(keyColumn)), new DiscardingListener()).close();
    }

    private ActionPlugin.ActionParams params(final String tableRef, final List<String> keys) {
        return plugin.params(new ActionPlugin.ActionParamsRequest(
                "row:panel.prices/view0#row-order", tableRef, keys));
    }

    /** Delivery is not the subject here; the TABLE SPEC the subscription carries is. */
    private static final class DiscardingListener implements SubscriptionListener {
        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
        }

        @Override
        public void onDelete(final RecordKey key) {
        }

        @Override
        public void onClear() {
        }
    }

    @Test
    void oneSelectedRowOfASymbolKeyedTableNamesTheInstrument() {
        serve(PRICES, MarketSimulatorPlugin.COL_SYMBOL);

        final ActionPlugin.ActionParams answer = params(PRICES, List.of("SYM3"));

        assertEquals("SYM3", answer.defaults().get("symbol"));
        assertEquals(100L, answer.defaults().get("qty"), "the house lot size the client cannot know");
    }

    @Test
    void aMultiRowSelectionNamesNoInstrument() {
        // The caller is about to submit one order per row and binds each symbol itself. A prefilled
        // symbol here would be one of them, silently, and the user would not see which.
        serve(PRICES, MarketSimulatorPlugin.COL_SYMBOL);

        final ActionPlugin.ActionParams answer = params(PRICES, List.of("SYM1", "SYM2"));

        assertNull(answer.defaults().get("symbol"));
        assertEquals(100L, answer.defaults().get("qty"), "the quantity defaults either way");
    }

    @Test
    void aSelectionFromATableKeyedBySomethingElseNamesNoInstrument() {
        // The blotter is keyed by order id. Prefilling `symbol` from it puts an order id in the
        // instrument field of an order form — and `symbol` is a bare string, so NOTHING downstream
        // would reject it. This is the case that has to fail closed rather than loudly.
        serve(PRICES, MarketSimulatorPlugin.COL_SYMBOL);
        serve(MarketSimulatorPlugin.BLOTTER_TABLE, MarketSimulatorPlugin.COL_ID);

        final ActionPlugin.ActionParams answer =
                params(MarketSimulatorPlugin.BLOTTER_TABLE, List.of("O-1"));

        assertNull(answer.defaults().get("symbol"));
        assertEquals(100L, answer.defaults().get("qty"));
    }

    @Test
    void aTableThisInstanceWasNeverGivenNamesNoInstrument() {
        // `table_ref` is CLIENT-SUPPLIED and, for a global- or panel-scoped action, only
        // entitlement-checked. "Anything that is not the blotter must be prices" was exactly the guess
        // that turns some other source's single selected row into an instrument; not knowing is the
        // fail-closed answer.
        serve(PRICES, MarketSimulatorPlugin.COL_SYMBOL);

        final ActionPlugin.ActionParams answer = params("tree", List.of("node-7"));

        assertNull(answer.defaults().get("symbol"),
                "a table this instance never served says nothing about what its keys mean");
        assertFalse(answer.isFailure(), "not knowing a symbol is an answer, not a refusal");
    }

    @Test
    void beforeAnySubscriptionItStillAnswers() {
        // params() can be called before the host has opened a single subscription, so the table map is
        // empty. The honest answer is the half it does know.
        final ActionPlugin.ActionParams answer = params(PRICES, List.of("SYM0"));

        assertNull(answer.defaults().get("symbol"));
        assertEquals(100L, answer.defaults().get("qty"));
    }
}
