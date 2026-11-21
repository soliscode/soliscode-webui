/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The plugin side of {@code pricesFromBook} (#302): the option, the subscribe order, and model-priced fills. */
class MarketSimulatorPricesFromBookTest {

    private static final int COUNT = 5;

    @Test
    void theOptionIsTrueOrFalseAndNothingElse() {
        assertTrue(MarketSimulatorPlugin.strictBool("k", "true"));
        assertTrue(MarketSimulatorPlugin.strictBool("k", " TRUE "));
        assertFalse(MarketSimulatorPlugin.strictBool("k", "False"));
        for (final String bad : new String[] {"yes", "1", "", "  ", "tru", null}) {
            assertThrows(IllegalArgumentException.class, () -> MarketSimulatorPlugin.strictBool("k", bad),
                    "'" + bad + "'");
        }
        // Init refuses a typo rather than reading it as false (the SPI's getBool would), and an unset
        // ${VAR}, which resolves to empty. Mutation: read it with getBool → no throw.
        for (final String bad : new String[] {"yes", ""}) {
            final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
            assertThrows(IllegalArgumentException.class, () -> plugin.init(
                    new SimplePluginContext("s", Map.of("pricesFromBook", bad), new Deferred())));
        }
    }

    /**
     * The feed's tap is registered FIRST: a tap that is refused (a null listener here) leaves no walk
     * scheduled. Mutation: schedule the walk first → a walk task with no owner.
     */
    @Test
    void aRefusedTapLeavesNoWalkRunning() {
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, Map.of("instrumentCount", "8", "bookInstruments",
                "3", "pricesFromBook", "true"));
        assertThrows(NullPointerException.class,
                () -> plugin.subscribe(TableSpec.of("prices", List.of(MarketSimulatorPlugin.COL_SYMBOL)), null));
        assertEquals(0, scheduler.repeating, "no walk and no feed tick were scheduled");
    }

    /**
     * A market order on a modelled symbol fills at the model's best ask for a BUY and best bid for a SELL;
     * with nothing subscribed the feed does not tick, so that is the paused start book, which a model built
     * from the same seed reproduces. Mutation: price model orders with the walk → the fills differ.
     */
    @Test
    void aMarketOrderOnAModelledSymbolFillsAtTheBestOppositePrice() {
        final OrderBookMarket model = new OrderBookMarket(COUNT, 10, 50, new BigDecimal("0.01"), 42L, () -> 0L);
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, config(true));
        final Capture blotter = new Capture();
        plugin.subscribe(TableSpec.of(MarketSimulatorPlugin.BLOTTER_TABLE, List.of(MarketSimulatorPlugin.COL_ID)),
                blotter);
        plugin.execute(order("SIM00002", "BUY"), new Quiet());
        plugin.execute(order("SIM00003", "SELL"), new Quiet());
        scheduler.runAll();
        final BigDecimal ask = model.priceOf(model.bestAskTicks(2));
        final BigDecimal bid = model.priceOf(model.bestBidTicks(3));
        assertEquals(List.of(ask, ask, ask), blotter.execPrices("ORD-1"));
        assertEquals(List.of(bid, bid, bid), blotter.execPrices("ORD-2"));
        assertEquals(ask, blotter.rows.get("ORD-1").getDecimal(MarketSimulatorPlugin.COL_PRICE), "the order row");
    }

    /**
     * Only an EXACT modelled symbol fills from the model: a client's {@code sim00002}, or a symbol outside
     * the universe, keeps today's seeded fill walk, the same fills the option-off plugin draws.
     */
    @Test
    void anyOtherSymbolKeepsTheFillWalk() {
        for (final String symbol : new String[] {"sim00002", "SIM2", "AAPL"}) {
            assertEquals(fills(false, symbol), fills(true, symbol), symbol);
        }
        assertNotEquals(fills(false, "SIM00002"), fills(true, "SIM00002"), "precondition: a modelled one differs");
    }

    /** A fill that fires after stop() is dropped and builds no new feed. Mutation: call marketFeed() → built. */
    @Test
    void aFillAfterStopIsDroppedAndBuildsNoFeed() {
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, config(true));
        plugin.execute(order("SIM00001", "BUY"), new Quiet());
        assertTrue(plugin.marketBuilt(), "precondition: placing the order built the feed");
        plugin.stop();
        scheduler.runAll();
        assertFalse(plugin.marketBuilt(), "a fill after stop built a feed");
    }

    /**
     * A market order on a modelled symbol placed after stop() is not booked: there is no market to price
     * it from, and none is built for it. An order on a walk symbol, placed the same way to the same
     * subscriber, is booked, so the subscriber would have seen the first. Mutation: drop the stopped
     * guard → the order is booked at a feed rebuilt after stop.
     */
    @Test
    void aModelledMarketOrderAfterStopIsNotBooked() {
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, config(true));
        plugin.stop();
        final Capture blotter = new Capture();
        plugin.subscribe(TableSpec.of(MarketSimulatorPlugin.BLOTTER_TABLE, List.of(MarketSimulatorPlugin.COL_ID)),
                blotter);
        plugin.execute(order("SIM00001", "BUY"), new Quiet());
        assertFalse(blotter.rows.containsKey("ORD-1"), "a modelled order after stop was booked");
        assertFalse(plugin.marketBuilt(), "the order built a feed after stop");
        assertTrue(scheduler.queued.isEmpty(), "fills were scheduled for an order never booked");
        plugin.execute(order("AAPL", "BUY"), new Quiet());
        assertEquals("AAPL", blotter.rows.get("ORD-2").getString(MarketSimulatorPlugin.COL_SYMBOL),
                "precondition: an order on a walk symbol is still booked");
    }

    /**
     * A LIMIT order on a modelled symbol keeps its price: every fill is at the limit, not at the model's
     * book. Mutation: consult the model for a limit order → the fills are at the best ask.
     */
    @Test
    void aLimitOrderOnAModelledSymbolFillsAtItsLimit() {
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, config(true));
        final Capture blotter = new Capture();
        plugin.subscribe(TableSpec.of(MarketSimulatorPlugin.BLOTTER_TABLE, List.of(MarketSimulatorPlugin.COL_ID)),
                blotter);
        final BigDecimal limit = new BigDecimal("12.34");
        plugin.execute(new CommandRequest("cmd.limitOrder", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "SIM00002").string("side", "BUY").decimal("price", limit)
                        .int64("qty", 30L).build(), Map.of(), Duration.ofSeconds(2)), new Quiet());
        scheduler.runAll();
        assertEquals(List.of(limit, limit, limit), blotter.execPrices("ORD-1"));
        assertEquals(limit, blotter.rows.get("ORD-1").getDecimal(MarketSimulatorPlugin.COL_PRICE), "the order row");
        assertFalse(plugin.marketBuilt(), "a limit order consulted the model");
    }

    /**
     * Each fill is priced when it is EMITTED, at the book as it is then: the market moves between fills
     * here (the feed ticks), and every execution's price is the best ask a book subscriber holds at that
     * moment. Mutation: price every fill at the placement price → a later fill disagrees.
     */
    @Test
    void eachFillIsPricedAtTheBookWhenItIsEmitted() {
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, config(true));
        final Capture blotter = new Capture();
        final Capture book = new Capture();
        plugin.subscribe(TableSpec.of(MarketSimulatorPlugin.BOOK_TABLE, List.of(OrderBookMarket.COL_SYMBOL,
                OrderBookMarket.COL_PRICE)), book);
        plugin.subscribe(TableSpec.of(MarketSimulatorPlugin.BLOTTER_TABLE, List.of(MarketSimulatorPlugin.COL_ID)),
                blotter);
        scheduler.runRepeating(0); // the feed's first tick: syncs the book
        plugin.execute(order("SIM00001", "BUY"), new Quiet());
        final List<BigDecimal> expected = new ArrayList<>();
        for (int fill = 0; fill < 3; fill++) {
            for (int t = 0; t < 40; t++) {
                scheduler.runRepeating(0); // the market moves before each fill
            }
            expected.add(bestAsk(book, "SIM00001"));
            scheduler.runNext();
        }
        assertEquals(expected, blotter.execPrices("ORD-1"));
        assertTrue(expected.stream().distinct().count() > 1, "precondition: the ask moved between fills");
    }

    /**
     * The split between producers: the feed's tap writes only the modelled symbols (SIM00000–SIM00002 with
     * bookInstruments 3), the walk only the rest, and an all-modelled config schedules the feed alone.
     * Mutations: walkFrom() → 0 (both write the modelled keys); `>=` → `>` in withModel (a walk over none).
     */
    @Test
    void theModelServesTheModelledSymbolsAndTheWalkTheRest() {
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, Map.of("instrumentCount", "8", "bookInstruments",
                "3", "pricesFromBook", "true", "updatesPerTick", "4"));
        final Set<String> seen = new TreeSet<>();
        final SubscriptionListener prices = new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                seen.add(key.value());
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
                seen.add(key.value());
            }

            @Override
            public void onDelete(final RecordKey key) {
                throw new AssertionError("prices never deletes");
            }

            @Override
            public void onClear() {
                throw new AssertionError("prices never clears");
            }
        };
        plugin.subscribe(TableSpec.of("prices", List.of(MarketSimulatorPlugin.COL_SYMBOL)), prices);
        assertEquals(2, scheduler.repeating, "the feed's tick and the walk");
        for (int t = 0; t < 20; t++) {
            scheduler.runRepeating(0);
        }
        assertEquals(Set.of("SIM00000", "SIM00001", "SIM00002"), seen, "the feed writes the modelled");
        seen.clear();
        for (int t = 0; t < 20; t++) {
            scheduler.runRepeating(1);
        }
        assertEquals(Set.of("SIM00003", "SIM00004", "SIM00005", "SIM00006", "SIM00007"), seen,
                "the walk writes the rest");

        final Deferred allModelled = new Deferred();
        started(allModelled, Map.of("instrumentCount", "3", "pricesFromBook", "true"))
                .subscribe(TableSpec.of("prices", List.of(MarketSimulatorPlugin.COL_SYMBOL)), prices);
        assertEquals(1, allModelled.repeating, "every symbol modelled: the feed alone, no walk");
    }

    private static BigDecimal bestAsk(final Capture book, final String symbol) {
        BigDecimal best = null;
        for (final FieldMap level : book.rows.values()) {
            if (symbol.equals(level.getString(OrderBookMarket.COL_SYMBOL))
                    && level.getLong(OrderBookMarket.COL_ASK_SIZE) > 0) {
                final BigDecimal p = level.getDecimal(OrderBookMarket.COL_PRICE);
                best = best == null || p.compareTo(best) < 0 ? p : best;
            }
        }
        return best;
    }

    private static List<BigDecimal> fills(final boolean fromBook, final String symbol) {
        final Deferred scheduler = new Deferred();
        final MarketSimulatorPlugin plugin = started(scheduler, config(fromBook));
        final Capture blotter = new Capture();
        plugin.subscribe(TableSpec.of(MarketSimulatorPlugin.BLOTTER_TABLE, List.of(MarketSimulatorPlugin.COL_ID)),
                blotter);
        plugin.execute(order(symbol, "BUY"), new Quiet());
        scheduler.runAll();
        return blotter.execPrices("ORD-1");
    }

    private static Map<String, String> config(final boolean fromBook) {
        return Map.of("instrumentCount", Integer.toString(COUNT), "pricesFromBook", Boolean.toString(fromBook),
                "fillsPerOrder", "3", "fillDelayMs", "1");
    }

    private static MarketSimulatorPlugin started(final Scheduler scheduler, final Map<String, String> config) {
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        plugin.init(new SimplePluginContext("market-sim", config, scheduler));
        plugin.start();
        return plugin;
    }

    private static CommandRequest order(final String symbol, final String side) {
        return new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().string("symbol", symbol).string("side", side).int64("qty", 30L).build(),
                Map.of(), Duration.ofSeconds(2));
    }

    /** Queues one-shot work for {@link #runAll}; counts repeating schedules and never runs them. */
    private static final class Deferred implements Scheduler {

        private final List<Runnable> queued = new ArrayList<>();
        private final List<Runnable> repeatingTasks = new ArrayList<>();
        private int repeating;

        @Override
        public void execute(final Runnable task) {
            queued.add(task);
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            queued.add(task);
            return handle();
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            repeating++;
            repeatingTasks.add(task);
            return handle();
        }

        /** Run the repeating task registered {@code nth} (0-based), once. */
        void runRepeating(final int nth) {
            repeatingTasks.get(nth).run();
        }

        /** Run the next queued one-shot task. */
        void runNext() {
            queued.remove(0).run();
        }

        void runAll() {
            while (!queued.isEmpty()) {
                queued.remove(0).run();
            }
        }

        private static ScheduledHandle handle() {
            return new ScheduledHandle() {
                private boolean cancelled;

                @Override
                public void cancel() {
                    cancelled = true;
                }

                @Override
                public boolean isCancelled() {
                    return cancelled;
                }
            };
        }
    }

    /** The blotter as a downstream cache holds it, plus every execution's price in order per order. */
    private static final class Capture implements SubscriptionListener {

        private final Map<String, FieldMap> rows = new HashMap<>();
        private final Map<String, List<BigDecimal>> execs = new HashMap<>();

        List<BigDecimal> execPrices(final String orderId) {
            return execs.getOrDefault(orderId, List.of());
        }

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            rows.put(key.value(), fields);
            if ("exec".equals(fields.getString(MarketSimulatorPlugin.COL_KIND))) {
                execs.computeIfAbsent(fields.getString(MarketSimulatorPlugin.COL_PARENT), k -> new ArrayList<>())
                        .add(fields.getDecimal(MarketSimulatorPlugin.COL_PRICE));
            }
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            rows.merge(key.value(), changed, FieldMap::merge);
        }

        @Override
        public void onDelete(final RecordKey key) {
            rows.remove(key.value());
        }

        @Override
        public void onClear() {
            rows.clear();
        }
    }

    private static final class Quiet implements CommandCallback {
        @Override
        public void ack() {
            // not asserted
        }

        @Override
        public void result(final FieldMap payload) {
            // not asserted
        }

        @Override
        public void reject(final String code, final String message, final List<FieldError> fieldErrors) {
            // not asserted
        }
    }
}
