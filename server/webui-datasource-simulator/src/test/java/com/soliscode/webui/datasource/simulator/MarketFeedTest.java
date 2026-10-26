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

    /** The panel rule, on the whole result (so total() === rows().length holds). */
    private static boolean looksLikeOneBook(final Map<String, FieldMap> rows) {
        final long symbols =
                rows.values().stream().map(r -> r.getString(OrderBookMarket.COL_SYMBOL)).distinct().count();
        final boolean bid = rows.values().stream().anyMatch(r -> r.getLong(OrderBookMarket.COL_BID_SIZE) > 0);
        final boolean ask = rows.values().stream().anyMatch(r -> r.getLong(OrderBookMarket.COL_ASK_SIZE) > 0);
        return symbols == 1 && bid && ask;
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
