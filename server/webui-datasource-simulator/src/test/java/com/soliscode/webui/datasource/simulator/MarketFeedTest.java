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

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The feed's delivery contract (#294), with the tick driven by hand: what a subscriber holds after
 * applying every delivery equals the model, including after its listener throws.
 */
class MarketFeedTest {

    private static final int COUNT = 4;
    private static final int DEPTH = 5;
    private static final int HISTORY = 8;

    private final ManualScheduler scheduler = new ManualScheduler();
    private final OrderBookMarket market =
            new OrderBookMarket(COUNT, DEPTH, HISTORY, new BigDecimal("0.01"), 21L, () -> 5L);
    private final MarketFeed feed = new MarketFeed(market, scheduler, Duration.ofMillis(10), 25,
            System.getLogger("test"));

    @Test
    void aSubscriberGetsItsRowsOnTheNextTickNotInsideSubscribe() {
        final Replica replica = new Replica();
        feed.subscribe(MarketFeed.Table.BOOK, replica);
        assertEquals(0, replica.deliveries, "nothing is delivered inside subscribe");
        assertEquals(1, scheduler.scheduled, "the first subscriber starts the tick");
        feed.tick();
        assertTrue(replica.deliveries >= COUNT * (2 * DEPTH), "the whole book arrives on the tick");
        assertEquals(1, replica.clears, "after a clear");
    }

    @Test
    void appliedDeliveriesEqualTheModel() {
        final Replica book = new Replica();
        final Replica trades = new Replica();
        feed.subscribe(MarketFeed.Table.BOOK, book);
        feed.subscribe(MarketFeed.Table.TRADES, trades);
        for (int t = 0; t < 400; t++) {
            feed.tick();
            assertEquals(modelBook(), book.rows, "book after tick " + t);
            assertEquals(modelTrades(), trades.rows, "trades after tick " + t);
        }
        assertTrue(book.patches > 0 && book.deletes > 0 && book.records > COUNT * 2 * DEPTH,
                "the book moved: inserts, patches and deletes all happened");
    }

    /**
     * After each completed tick, every visible last-trade row matches the newest retained trade. (Not
     * an atomic guarantee: within a tick, a client may briefly see one table ahead of the other.)
     */
    @Test
    void theBookAndTheTapeAgree() {
        final Replica book = new Replica();
        final Replica trades = new Replica();
        feed.subscribe(MarketFeed.Table.BOOK, book);
        feed.subscribe(MarketFeed.Table.TRADES, trades);
        for (int t = 0; t < 200; t++) {
            feed.tick();
            for (int i = 0; i < COUNT; i++) {
                final String symbol = MarketSimulatorPlugin.symbol(i);
                FieldMap newest = null;
                for (final FieldMap trade : trades.rows.values()) {
                    if (symbol.equals(trade.getString(OrderBookMarket.COL_SYMBOL)) && (newest == null
                            || trade.getLong(OrderBookMarket.COL_SEQ) > newest.getLong(OrderBookMarket.COL_SEQ))) {
                        newest = trade;
                    }
                }
                for (final FieldMap level : book.rows.values()) {
                    if (symbol.equals(level.getString(OrderBookMarket.COL_SYMBOL))
                            && level.getBool(OrderBookMarket.COL_LAST)) {
                        assertEquals(newest.getDecimal(OrderBookMarket.COL_PRICE),
                                level.getDecimal(OrderBookMarket.COL_PRICE), symbol + " at tick " + t);
                    }
                }
            }
        }
    }

    /**
     * A new stream may face rows an earlier one left in the host's cache, which outlives streams and
     * plugin instances: the first sync must remove them, not only upsert over them.
     */
    @Test
    void aNewSubscriberStartsFromAClearNotOnTopOfStaleRows() {
        final Replica stale = new Replica();
        stale.rows.put("SIM00000|1.00", FieldMap.builder().string(OrderBookMarket.COL_SYMBOL, "SIM00000").build());
        stale.rows.put(OrderBookMarket.tradeKey("SIM00000", HISTORY - 1), FieldMap.empty());
        feed.subscribe(MarketFeed.Table.BOOK, stale);
        feed.tick();
        assertEquals(modelBook(), stale.rows, "no row from before the stream survives");
    }

    /** Close the book while the tape keeps the market moving, then reopen it over the old rows. */
    @Test
    void reopeningTheBookAfterTheMarketMovedLeavesNoStalePrices() {
        final Replica book = new Replica();
        final Subscription bookSub = feed.subscribe(MarketFeed.Table.BOOK, book);
        feed.subscribe(MarketFeed.Table.TRADES, new Replica());
        feed.tick();
        bookSub.close();
        for (int t = 0; t < 200; t++) {
            feed.tick();
        }
        assertFalse(modelBook().keySet().containsAll(book.rows.keySet()),
                "precondition: the market moved, so the old book holds prices it has left");
        feed.subscribe(MarketFeed.Table.BOOK, book);
        feed.tick();
        assertEquals(modelBook(), book.rows);
    }

    @Test
    void aListenerThatThrowsOnItsFirstRowIsResyncedAndConverges() {
        final Replica replica = new Replica();
        replica.failOn = 1;
        feed.subscribe(MarketFeed.Table.BOOK, replica);
        feed.tick();
        assertEquals(0, replica.clears, "the first callback, the clear, threw");
        feed.tick();
        assertEquals(1, replica.clears, "the next tick retries the whole clear-and-image sequence");
        assertEquals(modelBook(), replica.rows);
        for (int t = 0; t < 50; t++) {
            feed.tick();
        }
        assertEquals(modelBook(), replica.rows);
    }

    @Test
    void aListenerThatThrowsMidStreamIsResyncedAndConverges() {
        final Replica book = new Replica();
        final Replica trades = new Replica();
        book.failOn = 900;
        trades.failOn = 40;
        feed.subscribe(MarketFeed.Table.BOOK, book);
        feed.subscribe(MarketFeed.Table.TRADES, trades);
        for (int t = 0; t < 100; t++) {
            feed.tick();
        }
        assertEquals(2, book.clears, "the initial sync, then the resync");
        assertEquals(2, trades.clears, "the initial sync, then the resync");
        assertEquals(modelBook(), book.rows);
        assertEquals(modelTrades(), trades.rows);
    }

    @Test
    void aFailingListenerDoesNotStarveTheOthers() {
        final Replica broken = new Replica();
        broken.failOn = 1;
        broken.failAlways = true;
        final Replica healthy = new Replica();
        feed.subscribe(MarketFeed.Table.BOOK, broken);
        feed.subscribe(MarketFeed.Table.BOOK, healthy);
        for (int t = 0; t < 30; t++) {
            feed.tick();
        }
        assertEquals(modelBook(), healthy.rows);
    }

    @Test
    void closeStopsDeliveryAndTheLastCloseCancelsTheTick() {
        final Replica a = new Replica();
        final Replica b = new Replica();
        final Subscription subA = feed.subscribe(MarketFeed.Table.BOOK, a);
        final Subscription subB = feed.subscribe(MarketFeed.Table.TRADES, b);
        feed.tick();
        subA.close();
        final int before = a.deliveries;
        feed.tick();
        assertEquals(before, a.deliveries, "nothing after close returns");
        assertEquals(0, scheduler.cancelled);
        subB.close();
        subB.close();
        assertEquals(1, scheduler.cancelled, "the last close cancels the tick, once");
    }

    /** A run in flight when the last subscriber closed must not advance the market. */
    @Test
    void theMarketDoesNotMoveWhileNobodyIsSubscribed() {
        final Subscription sub = feed.subscribe(MarketFeed.Table.BOOK, new Replica());
        feed.tick();
        sub.close();
        final Map<String, FieldMap> frozen = modelBook();
        feed.tick();
        assertEquals(frozen, modelBook());
        final Replica later = new Replica();
        feed.subscribe(MarketFeed.Table.BOOK, later);
        assertEquals(2, scheduler.scheduled, "a new subscriber restarts the tick");
        feed.tick();
        assertEquals(modelBook(), later.rows);
    }

    @Test
    void stopDropsEveryoneAndRefusesNewSubscribers() {
        final Replica replica = new Replica();
        feed.subscribe(MarketFeed.Table.BOOK, replica);
        feed.tick();
        feed.stop();
        final int before = replica.deliveries;
        feed.tick();
        assertEquals(before, replica.deliveries);
        assertEquals(1, scheduler.cancelled);
        assertThrows(IllegalStateException.class, () -> feed.subscribe(MarketFeed.Table.BOOK, new Replica()));
    }

    /**
     * The book panels' unlinked rule (one symbol, the whole subscription in the window, a bid and an
     * ask) must not pass on a multi-instrument book at ANY point a client could observe, since the host
     * may flush between any two deliveries: during every sync (first, resubscribe, and after a listener
     * failure) and every tick. The replica holds the whole result, the worst case for the window check.
     */
    @Test
    void noObservableMultiInstrumentBookLooksLikeOneInstrument() {
        // Two instruments is the tightest case (one emptied symbol would leave exactly one); depth 1 is
        // the narrowest window, so every event moves the most of it.
        for (final int count : new int[] {2, COUNT}) {
            for (final int depth : new int[] {1, DEPTH}) {
                for (long seed = 1; seed <= 5; seed++) {
                    checkEveryDelivery(count, depth, seed);
                }
            }
        }
    }

    private static void checkEveryDelivery(final int count, final int depth, final long seed) {
        final MarketFeed market = new MarketFeed(
                new OrderBookMarket(count, depth, HISTORY, new BigDecimal("0.01"), seed, () -> 5L),
                new ManualScheduler(), Duration.ofMillis(10), 25, System.getLogger("test"));
        final String run = count + " instruments, depth " + depth + ", seed " + seed;
        final Replica book = new Replica();
        final int[] checked = {0};
        book.afterEach = () -> {
            checked[0]++;
            assertFalse(looksLikeOneBook(book.rows),
                    run + ", after delivery " + book.deliveries + ": " + book.rows.keySet());
        };
        final Subscription first = market.subscribe(MarketFeed.Table.BOOK, book);
        for (int t = 0; t < 100; t++) {
            market.tick();
        }
        first.close();
        market.subscribe(MarketFeed.Table.BOOK, book);
        book.failOn = book.deliveries + 7;
        for (int t = 0; t < 100; t++) {
            market.tick();
        }
        assertTrue(book.clears >= 3, run + ": first sync, resubscribe and post-failure resync ran: " + book.clears);
        assertTrue(checked[0] > 3 * count * 2 * depth, run + ": every delivery was checked: " + checked[0]);
    }

    /**
     * A listener may close its own subscription, or stop the feed, from inside a callback (the lock is
     * reentrant): it gets nothing after that call returns, and every other subscriber still gets every
     * delivery, during a sync and during a tick.
     */
    @Test
    void aListenerClosingFromItsOwnCallbackGetsNothingMoreAndOthersAreUnaffected() {
        closeFromCallback(1, false); // first callback of the sync (the clear)
        closeFromCallback(5, false); // mid-sync
        closeFromCallback(1, true); // the first delta of an event, in a tick after the sync
        final Replica stopper = new Replica();
        final Replica bystander = new Replica();
        stopper.afterEach = () -> {
            if (stopper.deliveries == 3) {
                feed.stop();
            }
        };
        feed.subscribe(MarketFeed.Table.BOOK, stopper);
        feed.subscribe(MarketFeed.Table.BOOK, bystander);
        feed.tick();
        assertEquals(3, stopper.deliveries, "nothing after stop");
        assertEquals(0, bystander.deliveries, "a stopped feed delivers to no one");
    }

    /** Close on the {@code nth} delivery, counted from the start or (if {@code inTick}) after the sync. */
    private static void closeFromCallback(final int nth, final boolean inTick) {
        final String run = "close on delivery " + nth + (inTick ? " of a tick" : " of the sync");
        final MarketFeed closing = new MarketFeed(
                new OrderBookMarket(COUNT, DEPTH, HISTORY, new BigDecimal("0.01"), 21L, () -> 5L),
                new ManualScheduler(), Duration.ofMillis(10), 25, System.getLogger("test"));
        final Replica other = new Replica();
        final Replica quitter = new Replica();
        final Replica tape = new Replica();
        closing.subscribe(MarketFeed.Table.BOOK, other);
        final Subscription[] own = new Subscription[1];
        final int[] base = {inTick ? -1 : 0};
        final int[] closedAt = {-1};
        quitter.afterEach = () -> {
            if (base[0] >= 0 && closedAt[0] < 0 && quitter.deliveries - base[0] == nth) {
                own[0].close();
                closedAt[0] = quitter.deliveries;
            }
        };
        own[0] = closing.subscribe(MarketFeed.Table.BOOK, quitter);
        closing.subscribe(MarketFeed.Table.TRADES, tape); // after the quitter: removal mid-loop must not skip it
        closing.tick();
        if (inTick) {
            base[0] = quitter.deliveries;
        }
        final int tapeBefore = tape.records;
        final long lastIdBefore = lastTradeId(tape);
        for (int t = 0; t < 20; t++) {
            closing.tick();
        }
        assertTrue(closedAt[0] > 0, run + ": the close ran");
        assertEquals(closedAt[0], quitter.deliveries, run + ": nothing after close returned");
        // tradeId is global and gap-free, so the tape must have received exactly one record per trade.
        assertEquals(lastTradeId(tape) - lastIdBefore, tape.records - tapeBefore,
                run + ": the subscriber after it got every trade");
        final Replica fresh = new Replica();
        closing.subscribe(MarketFeed.Table.BOOK, fresh);
        closing.tick();
        assertEquals(fresh.rows, other.rows, run + ": the other subscriber holds the whole book");
    }

    private static long lastTradeId(final Replica tape) {
        return tape.rows.values().stream().mapToLong(r -> r.getLong(OrderBookMarket.COL_TRADE_ID)).max().orElse(0L);
    }

    /**
     * When the only subscriber closes from inside a callback, the market pauses at once, not at the end
     * of the tick: in the sync (no event runs that tick) and mid-tick (the tick's remaining events do
     * not run). A later subscriber resumes from exactly that state.
     */
    @Test
    void theMarketPausesTheMomentItsOnlySubscriberClosesFromACallback() {
        final int perTick = 25;
        for (final boolean inTick : new boolean[] {false, true}) {
            final OrderBookMarket model =
                    new OrderBookMarket(COUNT, DEPTH, HISTORY, new BigDecimal("0.01"), 21L, () -> 5L);
            final MarketFeed solo = new MarketFeed(model, new ManualScheduler(), Duration.ofMillis(10), perTick,
                    System.getLogger("test"));
            final Replica only = new Replica();
            final Subscription[] own = new Subscription[1];
            final boolean[] armed = {!inTick};
            only.afterEach = () -> {
                if (armed[0]) {
                    armed[0] = false;
                    own[0].close();
                }
            };
            own[0] = solo.subscribe(MarketFeed.Table.BOOK, only);
            solo.tick();
            final long expected;
            if (inTick) {
                assertEquals(perTick, model.steps(), "the first tick ran all its events");
                armed[0] = true; // close on the first delta of the next tick's first event
                solo.tick();
                expected = perTick + 1;
            } else {
                expected = 0;
            }
            assertEquals(expected, model.steps(), "paused at the close (inTick " + inTick + ")");
            for (int t = 0; t < 5; t++) {
                solo.tick();
            }
            assertEquals(expected, model.steps(), "no subscriber, no events (inTick " + inTick + ")");
            final OrderBookMarket reference =
                    new OrderBookMarket(COUNT, DEPTH, HISTORY, new BigDecimal("0.01"), 21L, () -> 5L);
            for (long e = 0; e < expected; e++) {
                reference.step();
            }
            assertEquals(reference.step(), model.step(), "resumes from exactly the paused state");
        }
    }

    /** The positive control: with one instrument the rule passes once its book has arrived. */
    @Test
    void aSingleInstrumentBookLooksLikeOneBook() {
        final MarketFeed single = new MarketFeed(
                new OrderBookMarket(1, DEPTH, HISTORY, new BigDecimal("0.01"), 21L, () -> 5L),
                new ManualScheduler(), Duration.ofMillis(10), 25, System.getLogger("test"));
        final Replica book = new Replica();
        single.subscribe(MarketFeed.Table.BOOK, book);
        single.tick();
        assertTrue(looksLikeOneBook(book.rows));
    }

    /**
     * #302: the four projections agree at EVERY event boundary (one event per tick here), for every
     * symbol. prices.price = ohlc.close = the newest trade's price = the price of the book row whose
     * {@code last} is true, and prices.bidSize/askSize = the best levels' sizes. Before a symbol's first
     * trade, prices.price = ohlc.close = its start price. Mutation: diffPrices never patches (prices left
     * on its sync, as a walk-fed price would drift from the book) → red.
     */
    @Test
    void theFourTablesShowOneMarketAtEveryEvent() {
        final MarketFeed oneAtATime = new MarketFeed(market, new ManualScheduler(), Duration.ofMillis(10), 1,
                System.getLogger("test"), 1_000L);
        final Replica book = new Replica();
        final Replica trades = new Replica();
        final Replica prices = new Replica();
        final Replica bars = new Replica();
        oneAtATime.subscribe(MarketFeed.Table.BOOK, book);
        oneAtATime.subscribe(MarketFeed.Table.TRADES, trades);
        oneAtATime.subscribe(MarketFeed.Table.PRICES, prices);
        oneAtATime.subscribe(MarketFeed.Table.OHLC, bars);
        int traded = 0;
        for (int t = 0; t < 600; t++) {
            oneAtATime.tick();
            for (int i = 0; i < COUNT; i++) {
                traded += assertOneMarket(MarketSimulatorPlugin.symbol(i), t, book, trades, prices, bars);
            }
        }
        assertTrue(traded > COUNT * 100, "the symbols traded, so the tape checks ran");
        assertTrue(prices.patches > 100 && bars.patches > 100, "prices and bars moved");
        assertEquals(0, prices.clears + bars.clears, "prices and bars sync without a clear");
    }

    /**
     * One symbol's four projections at event {@code t}: the candle close, the book's last row and the
     * newest trade are the quoted price, and the quoted sizes are the best levels'.
     *
     * @return 1 when the symbol has traded (so the tape check ran), else 0
     */
    private static int assertOneMarket(final String symbol, final int t, final Replica book, final Replica trades,
            final Replica prices, final Replica bars) {
        final FieldMap quote = prices.rows.get(symbol);
        final BigDecimal price = quote.getDecimal(MarketSimulatorPlugin.COL_PRICE);
        assertEquals(price, bars.rows.get(symbol).getDecimal(MarketSimulatorPlugin.COL_OHLC_CLOSE),
                symbol + " candle close at event " + t);
        final long[] bestSizes = bestSizes(book, symbol, price, t);
        final FieldMap newest = newestTrade(trades, symbol);
        int traded = 0;
        if (newest != null) {
            traded = 1;
            assertEquals(newest.getDecimal(OrderBookMarket.COL_PRICE), price, symbol + " tape at event " + t);
        }
        assertEquals(bestSizes[0], quote.getLong(MarketSimulatorPlugin.COL_BID_SIZE), symbol + " bid at " + t);
        assertEquals(bestSizes[1], quote.getLong(MarketSimulatorPlugin.COL_ASK_SIZE), symbol + " ask at " + t);
        return traded;
    }

    /** The symbol's newest trade by seq, or null before its first. */
    private static FieldMap newestTrade(final Replica trades, final String symbol) {
        FieldMap newest = null;
        for (final FieldMap trade : trades.rows.values()) {
            if (symbol.equals(trade.getString(OrderBookMarket.COL_SYMBOL)) && (newest == null
                    || trade.getLong(OrderBookMarket.COL_SEQ) > newest.getLong(OrderBookMarket.COL_SEQ))) {
                newest = trade;
            }
        }
        return newest;
    }

    /**
     * The symbol's best bid and ask sizes, {@code {bid, ask}} (0 for an empty side), asserting on the way
     * that the book row marked {@code last} is at {@code price}.
     */
    private static long[] bestSizes(final Replica book, final String symbol, final BigDecimal price, final int t) {
        BigDecimal bestBid = null;
        BigDecimal bestAsk = null;
        final long[] sizes = new long[2];
        for (final FieldMap level : book.rows.values()) {
            if (!symbol.equals(level.getString(OrderBookMarket.COL_SYMBOL))) {
                continue;
            }
            final BigDecimal p = level.getDecimal(OrderBookMarket.COL_PRICE);
            if (level.getBool(OrderBookMarket.COL_LAST)) {
                assertEquals(price, p, symbol + " book last row at event " + t);
            }
            if (level.getLong(OrderBookMarket.COL_BID_SIZE) > 0 && (bestBid == null || p.compareTo(bestBid) > 0)) {
                bestBid = p;
                sizes[0] = level.getLong(OrderBookMarket.COL_BID_SIZE);
            }
            if (level.getLong(OrderBookMarket.COL_ASK_SIZE) > 0 && (bestAsk == null || p.compareTo(bestAsk) < 0)) {
                bestAsk = p;
                sizes[1] = level.getLong(OrderBookMarket.COL_ASK_SIZE);
            }
        }
        return sizes;
    }

    /**
     * #302: a bar is built from trades by each trade's own time. Recomputed here from the tape (the first
     * bar a doji at the start price, volume 0; a trade in the bar's bucket extends it; one in ANY other
     * bucket, the clock stepping back included, rolls it), with no bar for a bucket without a trade. A
     * roll patch carries the new barStart and every price column. Mutations: roll only on a later bucket
     * → the step-back case diverges; a roll patch of only the changed columns → the shape check fails.
     */
    @Test
    void barsAreBuiltFromTradesByTheirOwnTime() {
        final long[] clock = {10_000L};
        final OrderBookMarket timed =
                new OrderBookMarket(COUNT, DEPTH, HISTORY, new BigDecimal("0.01"), 21L, () -> clock[0]);
        final MarketFeed bars = new MarketFeed(timed, new ManualScheduler(), Duration.ofMillis(10), 3,
                System.getLogger("test"), 1_000L);
        final Map<String, FieldMap> expected = new HashMap<>();
        for (int i = 0; i < COUNT; i++) {
            final BigDecimal start = timed.priceOf(timed.lastPriceTicks(i));
            expected.put(timed.symbol(i), bar(timed.symbol(i), 10_000L, start, start, start, start, 0L));
        }
        final Replica replica = new Replica();
        final List<FieldMap> rolls = new ArrayList<>();
        final SubscriptionListener ohlc = new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                replica.onRecord(key, fields);
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
                if (changed.get(MarketSimulatorPlugin.COL_OHLC_BAR_START) != null) {
                    rolls.add(changed);
                }
                replica.onPatch(key, changed);
            }

            @Override
            public void onDelete(final RecordKey key) {
                replica.onDelete(key);
            }

            @Override
            public void onClear() {
                replica.onClear();
            }
        };
        final SubscriptionListener tape = new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap trade) {
                final String symbol = trade.getString(OrderBookMarket.COL_SYMBOL);
                final BigDecimal p = trade.getDecimal(OrderBookMarket.COL_PRICE);
                final long size = trade.getLong(OrderBookMarket.COL_SIZE);
                final long bucket = Math.floorDiv(trade.getLong(OrderBookMarket.COL_TIME), 1_000L) * 1_000L;
                final FieldMap old = expected.get(symbol);
                expected.put(symbol, bucket != old.getLong(MarketSimulatorPlugin.COL_OHLC_BAR_START)
                        ? bar(symbol, bucket, p, p, p, p, size)
                        : bar(symbol, bucket, old.getDecimal(MarketSimulatorPlugin.COL_OHLC_OPEN),
                                old.getDecimal(MarketSimulatorPlugin.COL_OHLC_HIGH).max(p),
                                old.getDecimal(MarketSimulatorPlugin.COL_OHLC_LOW).min(p), p,
                                old.getLong(MarketSimulatorPlugin.COL_OHLC_VOLUME) + size));
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
                throw new AssertionError("trades only sends full rows");
            }

            @Override
            public void onDelete(final RecordKey key) {
                throw new AssertionError("trades never deletes");
            }

            @Override
            public void onClear() {
                // the sync's clear: the ring is empty at the start
            }
        };
        bars.subscribe(MarketFeed.Table.OHLC, ohlc);
        bars.subscribe(MarketFeed.Table.TRADES, tape);
        final long[] steps = {0L, 300L, 400L, 900L, -2_500L, 1_200L, 0L, 5_000L};
        for (int t = 0; t < 400; t++) {
            clock[0] += steps[t % steps.length];
            bars.tick();
            assertEquals(expected, replica.rows, "bars after tick " + t);
        }
        assertTrue(rolls.size() > COUNT * 10, "bars rolled, the step back among them");
        for (final FieldMap roll : rolls) {
            for (final String column : List.of(MarketSimulatorPlugin.COL_OHLC_OPEN, MarketSimulatorPlugin.COL_OHLC_HIGH,
                    MarketSimulatorPlugin.COL_OHLC_LOW, MarketSimulatorPlugin.COL_OHLC_CLOSE,
                    MarketSimulatorPlugin.COL_OHLC_VOLUME)) {
                assertTrue(roll.get(column) != null, "a roll carries " + column + ": " + roll);
            }
            assertEquals(roll.getDecimal(MarketSimulatorPlugin.COL_OHLC_OPEN),
                    roll.getDecimal(MarketSimulatorPlugin.COL_OHLC_CLOSE), "a new bar opens at its first trade");
        }
    }

    /** A doji until the first trade: a fresh feed's synced bars are the start price with volume 0. */
    @Test
    void theFirstBarIsADojiAtTheStartPrice() {
        final MarketFeed fresh = new MarketFeed(new OrderBookMarket(COUNT, DEPTH, HISTORY, new BigDecimal("0.01"),
                21L, () -> 4_321L), new ManualScheduler(), Duration.ofMillis(10), 0, System.getLogger("test"),
                1_000L);
        final Replica bars = new Replica();
        fresh.subscribe(MarketFeed.Table.OHLC, bars);
        fresh.tick(); // syncs; zero events per tick, so nothing trades
        for (int i = 0; i < COUNT; i++) {
            final String symbol = MarketSimulatorPlugin.symbol(i);
            final BigDecimal start = market.priceOf(market.lastPriceTicks(i)); // same seed, unstepped
            assertEquals(bar(symbol, 4_000L, start, start, start, start, 0L), bars.rows.get(symbol), symbol);
        }
    }

    /**
     * #302: a prices sync replaces a stale row with a full one and sends NO clear, so a row the plugin's
     * walk owns (an unmodelled symbol) survives. Mutation: send a clear first → the walk's row is gone.
     */
    @Test
    void aPricesSyncReplacesStaleRowsWithoutAClear() {
        final Replica replica = new Replica();
        replica.rows.put("SIM00000", FieldMap.builder().string(MarketSimulatorPlugin.COL_SYMBOL, "SIM00000")
                .decimal(MarketSimulatorPlugin.COL_PRICE, new BigDecimal("999.99")).build());
        final FieldMap walkRow = FieldMap.builder().string(MarketSimulatorPlugin.COL_SYMBOL, "SIM00099").build();
        replica.rows.put("SIM00099", walkRow);
        feed.subscribe(MarketFeed.Table.PRICES, replica);
        feed.tick();
        assertEquals(0, replica.clears);
        assertEquals(walkRow, replica.rows.get("SIM00099"), "the walk's row is not this feed's to clear");
        for (int i = 0; i < COUNT; i++) {
            final String symbol = MarketSimulatorPlugin.symbol(i);
            assertEquals(market.priceOf(market.lastPriceTicks(i)),
                    replica.rows.get(symbol).getDecimal(MarketSimulatorPlugin.COL_PRICE), symbol);
        }
    }

    /**
     * Every prices patch carries {@code lastUpdate}, and after a trade it is the trade's own time (the
     * model's clock). Mutation: send only the changed columns → a same-millisecond patch lacks it.
     */
    @Test
    void everyPricesPatchCarriesLastUpdateAtTheTradesTime() {
        final long[] clock = {1_000L};
        final OrderBookMarket timed =
                new OrderBookMarket(COUNT, DEPTH, HISTORY, new BigDecimal("0.01"), 21L, () -> clock[0]);
        final MarketFeed oneAtATime = new MarketFeed(timed, new ManualScheduler(), Duration.ofMillis(10), 1,
                System.getLogger("test"), 1_000L);
        final List<FieldMap> patches = new ArrayList<>();
        final Map<String, Long> lastTradeTime = new HashMap<>();
        final Replica prices = new Replica();
        oneAtATime.subscribe(MarketFeed.Table.PRICES, new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                prices.onRecord(key, fields);
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
                patches.add(changed);
                prices.onPatch(key, changed);
            }

            @Override
            public void onDelete(final RecordKey key) {
                prices.onDelete(key);
            }

            @Override
            public void onClear() {
                prices.onClear();
            }
        });
        oneAtATime.subscribe(MarketFeed.Table.TRADES, new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                lastTradeTime.put(fields.getString(OrderBookMarket.COL_SYMBOL),
                        fields.getLong(OrderBookMarket.COL_TIME));
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
                // trades sends full rows only
            }

            @Override
            public void onDelete(final RecordKey key) {
                // never
            }

            @Override
            public void onClear() {
                // the sync's clear
            }
        });
        for (int t = 0; t < 300; t++) {
            clock[0] += t % 3 == 0 ? 1 : 0; // most events share a clock reading with the one before
            oneAtATime.tick();
        }
        assertTrue(patches.size() > 100, "prices moved");
        for (final FieldMap patch : patches) {
            assertTrue(patch.get(MarketSimulatorPlugin.COL_LAST_UPDATE) != null,
                    "a patch without lastUpdate: " + patch);
        }
        for (final Map.Entry<String, Long> trade : lastTradeTime.entrySet()) {
            final long lastUpdate = prices.rows.get(trade.getKey()).getLong(MarketSimulatorPlugin.COL_LAST_UPDATE);
            assertTrue(lastUpdate >= trade.getValue(), trade.getKey() + " lastUpdate is at or after its last trade");
        }
    }

    private static FieldMap bar(final String symbol, final long start, final BigDecimal open, final BigDecimal high,
            final BigDecimal low, final BigDecimal close, final long volume) {
        return FieldMap.builder()
                .string(MarketSimulatorPlugin.COL_SYMBOL, symbol)
                .int64(MarketSimulatorPlugin.COL_OHLC_BAR_START, start)
                .decimal(MarketSimulatorPlugin.COL_OHLC_OPEN, open)
                .decimal(MarketSimulatorPlugin.COL_OHLC_HIGH, high)
                .decimal(MarketSimulatorPlugin.COL_OHLC_LOW, low)
                .decimal(MarketSimulatorPlugin.COL_OHLC_CLOSE, close)
                .int64(MarketSimulatorPlugin.COL_OHLC_VOLUME, volume)
                .build();
    }

    /**
     * The panels' draw rule on the whole result, so {@code total() === rows().length} holds: the worst
     * case for the window check. {@link BookStateOracle} is pinned to the panels' copy by the shared vector.
     */
    private static boolean looksLikeOneBook(final Map<String, FieldMap> rows) {
        return BookStateOracle.BOOK.equals(BookStateOracle.verdict(rows.values(), rows.size()));
    }

    private Map<String, FieldMap> modelBook() {
        final Map<String, FieldMap> rows = new HashMap<>();
        for (int i = 0; i < COUNT; i++) {
            rows.putAll(market.bookRows(i));
        }
        return rows;
    }

    private Map<String, FieldMap> modelTrades() {
        final Map<String, FieldMap> rows = new HashMap<>();
        for (int i = 0; i < COUNT; i++) {
            rows.putAll(market.tradeRows(i));
        }
        return rows;
    }

    /** A listener that applies every delivery, as a downstream cache would. */
    private static final class Replica implements SubscriptionListener {

        private final Map<String, FieldMap> rows = new HashMap<>();
        private int deliveries;
        private int records;
        private int patches;
        private int deletes;
        private int clears;
        /** Throw on this delivery (1-based); 0 never. */
        private int failOn;
        private boolean failAlways;
        /** Called with the held rows after every delivery is applied. */
        private Runnable afterEach = () -> { };

        private void maybeFail() {
            deliveries++;
            if (failOn > 0 && (deliveries == failOn || failAlways && deliveries >= failOn)) {
                throw new IllegalStateException("listener failure " + deliveries);
            }
        }

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            maybeFail();
            records++;
            rows.put(key.value(), fields);
            afterEach.run();
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            maybeFail();
            patches++;
            assertTrue(rows.containsKey(key.value()), "a patch only for a held row: " + key);
            assertFalse(changed.columns().isEmpty(), "a patch carries a change");
            rows.merge(key.value(), changed, FieldMap::merge);
            afterEach.run();
        }

        @Override
        public void onDelete(final RecordKey key) {
            maybeFail();
            deletes++;
            rows.remove(key.value());
            afterEach.run();
        }

        @Override
        public void onClear() {
            maybeFail();
            clears++;
            rows.clear();
            afterEach.run();
        }
    }

    /** Records schedule and cancel calls; the test calls {@link MarketFeed#tick()} itself. */
    private static final class ManualScheduler implements Scheduler {

        private int scheduled;
        private int cancelled;
        private final List<Runnable> tasks = new ArrayList<>();

        @Override
        public void execute(final Runnable task) {
            tasks.add(task);
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            scheduled++;
            return new ScheduledHandle() {
                private boolean done;

                @Override
                public void cancel() {
                    if (!done) {
                        done = true;
                        cancelled++;
                    }
                }

                @Override
                public boolean isCancelled() {
                    return done;
                }
            };
        }
    }
}
