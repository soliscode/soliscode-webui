package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
            return handle();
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
