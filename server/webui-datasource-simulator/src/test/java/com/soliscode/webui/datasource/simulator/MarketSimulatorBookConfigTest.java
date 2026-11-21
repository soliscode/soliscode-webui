/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The order-book config keys (#294): clamped counts, and a tick size that refuses init when malformed. */
class MarketSimulatorBookConfigTest {

    private final VirtualThreadScheduler scheduler = new VirtualThreadScheduler();

    @AfterEach
    void tearDown() {
        scheduler.close();
    }

    @Test
    void tickSizeDefaultsToOneCent() {
        assertEquals(new BigDecimal("0.01"), MarketSimulatorPlugin.tickSize(null));
    }

    @Test
    void aValidTickSizeIsKeptAtThePriceScale() {
        assertEquals(new BigDecimal("0.05"), MarketSimulatorPlugin.tickSize("0.05"));
        assertEquals(new BigDecimal("0.25"), MarketSimulatorPlugin.tickSize(" 0.250 "));
        assertEquals(new BigDecimal("1.00"), MarketSimulatorPlugin.tickSize("1"));
    }

    @Test
    void aMalformedTickSizeRefusesInit() {
        for (final String bad : List.of("", "abc", "0", "-0.01", "0.001", "1.01", "2", "NaN", "0x10")) {
            assertThrows(IllegalArgumentException.class, () -> MarketSimulatorPlugin.tickSize(bad), bad);
        }
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> plugin.init(new SimplePluginContext("book", Map.of("tickSize", "0.005"), scheduler)));
        assertTrue(refused.getMessage().contains("tickSize"), refused.getMessage());
    }

    /** Hostile exponents are refused by cheap checks, never expanded (measured: well under the bound). */
    @Test
    void aHostileTickSizeIsRefusedQuickly() {
        assertTimeoutPreemptively(Duration.ofMillis(500), () -> {
            for (final String bad : List.of("1E-2000000000", "1E+2000000000", "-1E+2000000000",
                    "0." + "0".repeat(100_000) + "1")) {
                assertThrows(IllegalArgumentException.class, () -> MarketSimulatorPlugin.tickSize(bad));
            }
        });
    }

    @Test
    void outOfRangeCountsAreClamped() {
        final MarketSimulatorPlugin low = init(Map.of("bookDepth", "0", "tradeHistory", "-5",
                "bookEventsPerTick", "0"));
        assertEquals(1, low.bookDepth());
        assertEquals(1, low.tradeHistory());
        assertEquals(1, low.bookEventsPerTick());
        final MarketSimulatorPlugin high = init(Map.of("bookDepth", "1000000000", "tradeHistory", "2147483647",
                "bookEventsPerTick", "99999", "ticksPerSecond", "5")); // 5,000 events x 104 rows: in budget
        assertEquals(50, high.bookDepth());
        assertEquals(1000, high.tradeHistory());
        assertEquals(1000, high.bookEventsPerTick());
        final MarketSimulatorPlugin unset = init(Map.of());
        assertEquals(10, unset.bookDepth());
        assertEquals(50, unset.tradeHistory());
        assertEquals(10, unset.bookEventsPerTick());
    }

    @Test
    void theBookModelsTheFirstHundredSymbolsByDefault() {
        assertEquals(100, init(Map.of("instrumentCount", "10000")).bookInstruments(),
                "the bundled 10k-instrument configs get a 100-symbol book");
        assertEquals(8, init(Map.of("instrumentCount", "8")).bookInstruments(), "never more than exist");
        assertEquals(8, init(Map.of("instrumentCount", "8", "bookInstruments", "500")).bookInstruments());
        assertEquals(1, init(Map.of("bookInstruments", "-3")).bookInstruments());
    }

    /** The budgets: each boundary is accepted, one over it is refused, and the worst case cannot overflow. */
    @Test
    void aBookOverItsRowOrRateBudgetRefusesInit() {
        // 2,000 symbols x (2 x 5 + 4 + 10 trades + 20 x 5 + 1 volume) = 250,000 entries: on the budget.
        MarketSimulatorPlugin.checkBookBudget(2_000, 5, 10, 1, 1);
        assertThrows(IllegalArgumentException.class,
                () -> MarketSimulatorPlugin.checkBookBudget(2_001, 5, 10, 1, 1));
        // Volume counts: depth 50 with one trade is 1,106 an instrument, so 226 fit and 227 do not;
        // without the volume term (105 each) 2,380 would.
        MarketSimulatorPlugin.checkBookBudget(226, 50, 1, 1, 1);
        assertThrows(IllegalArgumentException.class,
                () -> MarketSimulatorPlugin.checkBookBudget(227, 50, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> init(Map.of("instrumentCount", "10000",
                "bookInstruments", "10000", "tradeHistory", "1000")));
        // Exactly on, and one row over, the budget.
        MarketSimulatorPlugin.checkBookBudget(1, 1, 249_973, 1, 1);
        assertThrows(IllegalArgumentException.class,
                () -> MarketSimulatorPlugin.checkBookBudget(1, 1, 249_974, 1, 1));
        // The largest instrument count at a low rate: refused for its ROWS, which an int product would
        // overflow to -1,104 and so admit.
        final IllegalArgumentException huge = assertThrows(IllegalArgumentException.class,
                () -> MarketSimulatorPlugin.checkBookBudget(Integer.MAX_VALUE, 50, 1000, 1, 1));
        assertTrue(huge.getMessage().contains("rows"), huge.getMessage());
        MarketSimulatorPlugin.checkBookBudget(1, 1, 1, 100, 1000);
        assertThrows(IllegalArgumentException.class,
                () -> MarketSimulatorPlugin.checkBookBudget(1, 1, 1, 101, 1000));
        // Depth 48 rebuilds 100 rows an event: 6,000 events/s is 600,000 evaluations, on the budget.
        MarketSimulatorPlugin.checkBookBudget(1, 48, 1, 1, 6_000);
        final IllegalArgumentException evals = assertThrows(IllegalArgumentException.class,
                () -> MarketSimulatorPlugin.checkBookBudget(1, 48, 1, 1, 6_001));
        assertTrue(evals.getMessage().contains("row evaluations"), evals.getMessage());
        final IllegalArgumentException rate = assertThrows(IllegalArgumentException.class,
                () -> init(Map.of("ticksPerSecond", "2000000000", "bookEventsPerTick", "1000")));
        assertTrue(rate.getMessage().contains("1000 ticks/s"), "the book's tick rate is capped: " + rate);
        init(Map.of("ticksPerSecond", "2000000000", "bookEventsPerTick", "25")); // 25,000 x 24: on budget
    }

    /** The book serves only its modelled symbols, whatever the universe size. */
    @Test
    void theBookServesOnlyTheFirstBookInstrumentsSymbols() throws InterruptedException {
        final MarketSimulatorPlugin plugin = init(Map.of("instrumentCount", "300", "ticksPerSecond", "50"));
        plugin.start();
        final Set<String> symbols = ConcurrentHashMap.newKeySet();
        final CountDownLatch eventsBegan = new CountDownLatch(1);
        final Subscription sub = plugin.subscribe(TableSpec.of(MarketSimulatorPlugin.BOOK_TABLE,
                List.of(OrderBookMarket.COL_SYMBOL, OrderBookMarket.COL_PRICE)), new SubscriptionListener() {
                    @Override
                    public void onRecord(final RecordKey key, final FieldMap fields) {
                        symbols.add(fields.getString(OrderBookMarket.COL_SYMBOL));
                    }

                    @Override
                    public void onPatch(final RecordKey key, final FieldMap changed) {
                        eventsBegan.countDown();   // the sync (the whole image) is done before any event
                    }

                    @Override
                    public void onDelete(final RecordKey key) {
                        eventsBegan.countDown();
                    }

                    @Override
                    public void onClear() {
                    }
                });
        try {
            assertTrue(eventsBegan.await(5, TimeUnit.SECONDS));
            assertEquals(100, symbols.size());
            assertTrue(symbols.contains("SIM00099") && !symbols.contains("SIM00100"), "the first 100");
        } finally {
            sub.close();
            plugin.stop();
        }
    }

    private MarketSimulatorPlugin init(final Map<String, String> config) {
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        plugin.init(new SimplePluginContext("book", config, scheduler));
        return plugin;
    }
}
