/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The order-book model's invariants and determinism (#294), driven event by event. */
class OrderBookMarketTest {

    private static final BigDecimal CENT = new BigDecimal("0.01");

    private static OrderBookMarket market(final int count, final int depth, final int history,
            final BigDecimal tick, final long seed) {
        return new OrderBookMarket(count, depth, history, tick, seed, () -> 1_000L);
    }

    @Test
    void sameSeedYieldsTheSameEventsAndBooks() {
        final OrderBookMarket a = market(8, 5, 20, CENT, 7L);
        final OrderBookMarket b = market(8, 5, 20, CENT, 7L);
        for (int e = 0; e < 5_000; e++) {
            assertEquals(a.step(), b.step(), "event " + e);
        }
        for (int i = 0; i < 8; i++) {
            assertEquals(a.bookRows(i), b.bookRows(i));
            assertEquals(a.tradeRows(i), b.tradeRows(i));
        }
    }

    @Test
    void differentSeedsDiverge() {
        final OrderBookMarket a = market(8, 5, 20, CENT, 7L);
        final OrderBookMarket b = market(8, 5, 20, CENT, 8L);
        assertFalse(a.bookRows(0).equals(b.bookRows(0)) && a.bookRows(1).equals(b.bookRows(1)));
    }

    /** Every book, after every event, has the shape the design promises. */
    @Test
    void booksKeepTheirShapeThroughManyEvents() {
        final int depth = 6;
        final OrderBookMarket m = market(5, depth, 30, CENT, 42L);
        int trades = 0;
        for (int e = 0; e < 40_000; e++) {
            final OrderBookMarket.Event event = m.step();
            if (event.trade() != null) {
                trades++;
            }
            assertBookShape(m, event.symbol(), depth, CENT);
        }
        assertTrue(trades > 10_000, "about half the events trade: " + trades);
    }

    private static void assertBookShape(final OrderBookMarket m, final int i, final int depth,
            final BigDecimal tick) {
        final long bid = m.bestBidTicks(i);
        final long ask = m.bestAskTicks(i);
        final long spread = ask - bid;
        assertTrue(spread >= 1 && spread <= 5, "spread in [1, 5] ticks: " + spread);
        final List<FieldMap> rows = new ArrayList<>(m.bookRows(i).values());
        assertEquals(2 * depth + spread - 1, rows.size(), "deepest bid to deepest ask, gaps included");
        int lastRows = 0;
        BigDecimal previous = null;
        for (final FieldMap row : rows) {
            final BigDecimal price = row.getDecimal(OrderBookMarket.COL_PRICE);
            assertEquals(0, price.remainder(tick).signum(), "a multiple of the tick: " + price);
            assertTrue(price.signum() > 0, "no price reaches zero");
            if (previous != null) {
                assertEquals(previous.subtract(tick), price, "contiguous, one tick apart, descending");
            }
            previous = price;
            final long ticks = price.divide(tick).longValueExact();
            final long bidSize = row.getLong(OrderBookMarket.COL_BID_SIZE);
            final long askSize = row.getLong(OrderBookMarket.COL_ASK_SIZE);
            assertEquals(ticks <= bid, bidSize > 0, "bid size only at and below the best bid: " + row);
            assertEquals(ticks >= ask, askSize > 0, "ask size only at and above the best ask: " + row);
            assertEquals(bidSize > 0, row.getLong(OrderBookMarket.COL_BID_ORDERS) > 0, "orders go with size");
            assertEquals(askSize > 0, row.getLong(OrderBookMarket.COL_ASK_ORDERS) > 0, "orders go with size");
            assertEquals(0, bidSize % 100, "whole lots");
            if (row.getBool(OrderBookMarket.COL_LAST)) {
                lastRows++;
            }
        }
        assertTrue(lastRows <= 1, "at most one last-trade row");
    }

    /** Keys are canonical: one key per row, the price always at scale 2 in plain notation. */
    @Test
    void bookKeysAreCanonicalAndUnique() {
        final OrderBookMarket m = market(3, 4, 10, new BigDecimal("0.10"), 17L);
        for (int e = 0; e < 3_000; e++) {
            final int i = m.step().symbol();
            final java.util.Set<String> keys = new java.util.HashSet<>();
            for (final Map.Entry<String, FieldMap> row : m.bookRows(i).entrySet()) {
                final BigDecimal price = row.getValue().getDecimal(OrderBookMarket.COL_PRICE);
                assertEquals(2, price.scale(), "prices carry the price scale: " + price);
                assertEquals(row.getValue().getString(OrderBookMarket.COL_SYMBOL) + "|" + price.toPlainString(),
                        row.getKey());
                assertFalse(row.getKey().contains("E"), "plain notation, never an exponent");
                assertTrue(keys.add(row.getKey()), "one row per key");
            }
        }
        assertEquals("SIM00001|1.00", OrderBookMarket.bookKey("SIM00001", new BigDecimal("1.00")));
    }

    @Test
    void theLastRowIsTheLatestTradesPriceAndVolumeAccumulates() {
        final OrderBookMarket m = market(1, 10, 50, CENT, 3L);
        long traded = 0;
        OrderBookMarket.Event lastTrade = null;
        for (int e = 0; e < 2_000; e++) {
            final OrderBookMarket.Event event = m.step();
            if (event.trade() != null) {
                lastTrade = event;
                traded += event.trade().getLong(OrderBookMarket.COL_SIZE);
            }
        }
        assertNotNull(lastTrade);
        final BigDecimal lastPrice = lastTrade.trade().getDecimal(OrderBookMarket.COL_PRICE);
        long volumeShown = 0;
        boolean found = false;
        for (final FieldMap row : m.bookRows(0).values()) {
            volumeShown += row.getLong(OrderBookMarket.COL_VOLUME);
            if (row.getBool(OrderBookMarket.COL_LAST)) {
                found = true;
                assertEquals(lastPrice, row.getDecimal(OrderBookMarket.COL_PRICE));
            }
        }
        assertTrue(found, "the latest trade's price is in the book after 2,000 events");
        assertTrue(volumeShown > 0 && volumeShown <= traded, "volume shown " + volumeShown + " of " + traded);
    }

    @Test
    void tradesAreARingOfTheLatestTradeHistoryPerSymbol() {
        final int history = 7;
        final OrderBookMarket m = market(2, 5, history, CENT, 11L);
        final long[] seen = new long[2];
        long lastTradeId = 0;
        for (int e = 0; e < 3_000; e++) {
            final OrderBookMarket.Event event = m.step();
            if (event.trade() == null) {
                assertNull(event.tradeKey());
                continue;
            }
            final FieldMap trade = event.trade();
            final long seq = trade.getLong(OrderBookMarket.COL_SEQ);
            assertEquals(++seen[event.symbol()], seq, "per-symbol sequence from 1, no gaps");
            assertEquals(++lastTradeId, trade.getLong(OrderBookMarket.COL_TRADE_ID),
                    "one sequence across every symbol, from 1, no gaps: a mixed tape sorts by it");
            final long slot = trade.getLong(OrderBookMarket.COL_SLOT);
            assertEquals((seq - 1) % history, slot);
            assertEquals(OrderBookMarket.tradeKey(MarketSimulatorPlugin.symbol(event.symbol()), slot),
                    event.tradeKey());
            assertTrue(trade.getLong(OrderBookMarket.COL_SIZE) > 0);
            final String side = trade.getString(OrderBookMarket.COL_SIDE);
            assertTrue(OrderBookMarket.SIDE_BUY.equals(side) || OrderBookMarket.SIDE_SELL.equals(side));
        }
        for (int i = 0; i < 2; i++) {
            final Map<String, FieldMap> rows = m.tradeRows(i);
            assertEquals(history, rows.size(), "the ring holds exactly tradeHistory rows once full");
            final long newest = seen[i];
            for (final FieldMap row : rows.values()) {
                assertTrue(row.getLong(OrderBookMarket.COL_SEQ) > newest - history, "only the latest trades");
            }
        }
    }

    /**
     * The floor rule. At a 1.00 tick with 50 levels, the deepest bid is 49 ticks under the best, and
     * seed 180's only instrument starts at 50 ticks (its first draw is {@code nextInt(450) == 0}), so it
     * starts ON the floor: without the forced buy, the first emptied bid level prices the book at zero.
     */
    @Test
    void noPriceReachesZeroAtTheFloor() {
        final BigDecimal dollar = new BigDecimal("1.00");
        final OrderBookMarket m = market(1, 50, 10, dollar, 180L);
        assertEquals(50, m.bestBidTicks(0), "seed 180 starts on the floor");
        for (int e = 0; e < 60_000; e++) {
            final OrderBookMarket.Event event = m.step();
            assertTrue(m.bestBidTicks(event.symbol()) - 49 >= 1, "the deepest bid stays at or above one tick");
            if (event.trade() != null) {
                assertTrue(event.trade().getDecimal(OrderBookMarket.COL_PRICE).signum() > 0);
            }
        }
    }

    /**
     * The five-tick cap: seed 1 passes five ticks without it (measured: first at event 12,508; 505 times
     * in 5,000,000).
     */
    @Test
    void theSpreadNeverExceedsFiveTicks() {
        final OrderBookMarket m = market(1, 10, 10, CENT, 1L);
        for (int e = 0; e < 5_000_000; e++) {
            m.step();
            final long spread = m.bestAskTicks(0) - m.bestBidTicks(0);
            if (spread < 1 || spread > 5) {
                throw new AssertionError("spread " + spread + " after event " + e);
            }
        }
    }

    @Test
    void aTickThatDoesNotDivideOneStillPricesInWholeTicks() {
        final BigDecimal tick = new BigDecimal("0.03");
        final OrderBookMarket m = market(3, 4, 10, tick, 9L);
        for (int e = 0; e < 5_000; e++) {
            assertBookShape(m, m.step().symbol(), 4, tick);
        }
    }

    /**
     * The most rows one symbol's book can hold AT ANY POINT a client can observe (#295: the order book
     * panel's window must hold a linked book whole): 2 x depth + 4 between events, plus one mid-event,
     * since an event's inserts are sent before its deletes (MarketFeed.diffBook) and a pop followed by a
     * forced narrowing shifts the whole window one tick. Measured: the union reaches 2 x depth + 5 and
     * never more. The finance pack declares window 105 for depth 50 on this bound.
     */
    @Test
    void aBookHoldsAtMostTwoDepthPlusFiveRowsEvenMidEvent() {
        final int depth = 50;
        int settled = 0;
        int union = 0;
        // Deterministic in the seed: these four reach both bounds (the overshoot is ~1 event in 30,000).
        for (long seed = 1; seed <= 4; seed++) {
            final OrderBookMarket m = market(1, depth, 10, CENT, seed);
            Map<String, FieldMap> before = m.bookRows(0);
            for (int e = 0; e < 50_000; e++) {
                m.step();
                final Map<String, FieldMap> after = m.bookRows(0);
                final java.util.Set<String> both = new java.util.HashSet<>(before.keySet());
                both.addAll(after.keySet());
                settled = Math.max(settled, after.size());
                union = Math.max(union, both.size());
                before = after;
            }
        }
        assertEquals(2 * depth + 4, settled, "between events: both sides plus the widest spread's gap rows");
        assertEquals(2 * depth + 5, union, "mid-event: one row more, inserted before its delete");
    }

    @Test
    void volumeAtPriceIsBoundedAroundTheMid() {
        final int depth = 2;
        final OrderBookMarket m = market(1, depth, 10, CENT, 13L);
        for (int e = 0; e < 200_000; e++) {
            m.step();
            assertTrue(m.volumePrices(0) <= 2 * 10 * depth + 1,
                    "volume kept only within 10 x depth ticks of the mid: " + m.volumePrices(0));
            assertTrue(m.volumeFarthestFromMid(0) <= 10L * depth,
                    "event " + e + ": a volume price " + m.volumeFarthestFromMid(0) + " ticks from the mid");
        }
    }
}
