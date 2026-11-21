/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;

/**
 * The simulated limit order book behind the {@code book} and {@code trades} tables (#294; design in
 * docs/design/modules/server-apps-and-plugins.md, "Order-book and trade tables").
 *
 * <p>Pure and single-threaded: {@link MarketFeed} owns the lock and the schedule. Every random draw
 * comes from one {@link Random} seeded at construction, so the event sequence depends only on the seed.
 * Only the {@code time} column (wall clock, as {@code prices.lastUpdate}) is not reproducible.
 *
 * <p>Prices are held as integer TICKS ({@code price = ticks × tickSize}). A symbol's book holds
 * {@code depth} levels per side, contiguous from the best bid down and the best ask up, and the spread
 * is at least one tick. Only a trade empties a level.
 */
final class OrderBookMarket {

    static final String COL_SYMBOL = "symbol";
    static final String COL_PRICE = "price";
    static final String COL_BID_SIZE = "bidSize";
    static final String COL_ASK_SIZE = "askSize";
    static final String COL_BID_ORDERS = "bidOrders";
    static final String COL_ASK_ORDERS = "askOrders";
    static final String COL_VOLUME = "volume";
    static final String COL_LAST = "last";
    static final String COL_SLOT = "slot";
    static final String COL_SEQ = "seq";
    static final String COL_TRADE_ID = "tradeId";
    static final String COL_TIME = "time";
    static final String COL_SIZE = "size";
    static final String COL_SIDE = "side";

    static final String SIDE_BUY = "BUY";
    static final String SIDE_SELL = "SELL";

    /** Sizes are whole lots. */
    private static final long LOT = 100L;
    private static final int MAX_LEVEL_LOTS = 50;
    private static final int MAX_TRADE_LOTS = 10;
    private static final int MAX_ORDERS = 20;
    /** A spread wider than this many ticks is always narrowed. */
    private static final int MAX_SPREAD = 5;
    /** Volume-at-price is kept for prices within this many book depths of the mid. */
    private static final int VOLUME_RANGE_DEPTHS = 10;
    private static final int PRICE_SCALE = 2;
    private static final int PRICE_BASE = 50;
    private static final int PRICE_SPREAD = 450;

    private final int count;
    private final int depth;
    private final int history;
    private final BigDecimal tick;
    private final Random rnd;
    private final LongSupplier clockMicros;

    private final String[] symbols;
    private final long[] bestBid;
    private final long[] bestAsk;
    /** {@code bidSize[i][k]} is the size at {@code bestBid[i] - k}; asks likewise above the best ask. */
    private final long[][] bidSize;
    private final long[][] askSize;
    private final long[][] bidOrders;
    private final long[][] askOrders;
    private final long[] lastTick;
    /** Each symbol's start price, its initial best bid: the {@code prices} price before a first trade (#302). */
    private final long[] startTick;
    private final long[] seq;
    private final FieldMap[][] ring;
    /** The plugin-wide trade counter: increasing across every symbol, so a mixed tape sorts by it. */
    private long tradeId;
    private long steps;
    private final Map<Long, Long>[] volume;

    /** One event's outcome: the symbol it touched, and the trade it printed, if any (both null if none). */
    record Event(int symbol, @Nullable String tradeKey, @Nullable FieldMap trade) {
    }

    @SuppressWarnings("unchecked")
    OrderBookMarket(final int instrumentCount, final int bookDepth, final int tradeHistory,
            final BigDecimal tickSize, final long seed, final LongSupplier clock) {
        this.count = instrumentCount;
        this.depth = bookDepth;
        this.history = tradeHistory;
        this.tick = tickSize;
        this.rnd = new Random(seed);
        this.clockMicros = clock;
        this.symbols = new String[count];
        this.bestBid = new long[count];
        this.bestAsk = new long[count];
        this.bidSize = new long[count][depth];
        this.askSize = new long[count][depth];
        this.bidOrders = new long[count][depth];
        this.askOrders = new long[count][depth];
        this.lastTick = new long[count];
        this.startTick = new long[count];
        this.seq = new long[count];
        this.ring = new FieldMap[count][history];
        this.volume = new Map[count];
        for (int i = 0; i < count; i++) {
            symbols[i] = MarketSimulatorPlugin.symbol(i);
            // The nearest whole tick to the start price (a tick need not divide 1, e.g. 0.03).
            final long start = BigDecimal.valueOf(PRICE_BASE + rnd.nextInt(PRICE_SPREAD))
                    .divide(tick, 0, RoundingMode.HALF_UP).longValueExact();
            bestBid[i] = start;
            bestAsk[i] = start + 1;
            startTick[i] = start;
            for (int k = 0; k < depth; k++) {
                bidSize[i][k] = lots(MAX_LEVEL_LOTS);
                bidOrders[i][k] = orders();
                askSize[i][k] = lots(MAX_LEVEL_LOTS);
                askOrders[i][k] = orders();
            }
            lastTick[i] = -1L;
            volume[i] = new HashMap<>();
        }
    }

    int instrumentCount() {
        return count;
    }

    /**
     * Advance the market by one event: pick a symbol, then a trade or a book change, then maybe narrow
     * a wide spread. Returns what changed.
     */
    Event step() {
        steps++;
        final int i = rnd.nextInt(count);
        @Nullable String tradeKey = null;
        @Nullable FieldMap trade = null;
        if (rnd.nextBoolean()) {
            // The deepest bid must stay at or above one tick, so near the floor the aggressor buys.
            final boolean buy = rnd.nextBoolean() || bestBid[i] - depth < 1;
            final long wanted = lots(MAX_TRADE_LOTS);
            final long price;
            final long qty;
            if (buy) {
                price = bestAsk[i];
                qty = Math.min(wanted, askSize[i][0]);
                askSize[i][0] -= qty;
                if (askSize[i][0] == 0) {
                    popAsk(i);
                }
            } else {
                price = bestBid[i];
                qty = Math.min(wanted, bidSize[i][0]);
                bidSize[i][0] -= qty;
                if (bidSize[i][0] == 0) {
                    popBid(i);
                }
            }
            final long n = ++seq[i];
            final long slot = (n - 1) % history;
            lastTick[i] = price;
            volume[i].merge(price, qty, Long::sum);
            tradeKey = tradeKey(symbols[i], slot);
            trade = FieldMap.builder()
                    .string(COL_SYMBOL, symbols[i])
                    .int64(COL_SLOT, slot)
                    .int64(COL_SEQ, n)
                    .int64(COL_TRADE_ID, ++tradeId)
                    .int64(COL_TIME, clockMicros.getAsLong())
                    .decimal(COL_PRICE, price(price))
                    .int64(COL_SIZE, qty)
                    .string(COL_SIDE, buy ? SIDE_BUY : SIDE_SELL)
                    .build();
            ring[i][(int) slot] = trade;
        } else {
            final int level = rnd.nextInt(depth);
            if (rnd.nextBoolean()) {
                bidSize[i][level] = lots(MAX_LEVEL_LOTS);
                bidOrders[i][level] = orders();
            } else {
                askSize[i][level] = lots(MAX_LEVEL_LOTS);
                askOrders[i][level] = orders();
            }
        }
        final long spread = bestAsk[i] - bestBid[i];
        if (spread > 1 && (spread > MAX_SPREAD || rnd.nextInt(3) == 0)) {
            if (rnd.nextBoolean()) {
                pushBid(i);
            } else {
                pushAsk(i);
            }
        }
        // Last, after the spread may have narrowed: narrowing moves the mid, so pruning earlier can leave
        // a price outside the range (design round 4 found 21 ticks at depth 2).
        pruneVolume(i);
        return new Event(i, tradeKey, trade);
    }

    /**
     * The {@code book} rows of one symbol, keyed and ordered from the deepest ask down to the deepest
     * bid, gap prices included.
     */
    Map<String, FieldMap> bookRows(final int i) {
        final Map<String, FieldMap> rows = new LinkedHashMap<>();
        final long top = bestAsk[i] + depth - 1;
        final long bottom = bestBid[i] - depth + 1;
        for (long p = top; p >= bottom; p--) {
            final boolean bid = p <= bestBid[i];
            final boolean ask = p >= bestAsk[i];
            final BigDecimal price = price(p);
            rows.put(bookKey(symbols[i], price), FieldMap.builder()
                    .string(COL_SYMBOL, symbols[i])
                    .decimal(COL_PRICE, price)
                    .int64(COL_BID_SIZE, bid ? bidSize[i][(int) (bestBid[i] - p)] : 0L)
                    .int64(COL_ASK_SIZE, ask ? askSize[i][(int) (p - bestAsk[i])] : 0L)
                    .int64(COL_BID_ORDERS, bid ? bidOrders[i][(int) (bestBid[i] - p)] : 0L)
                    .int64(COL_ASK_ORDERS, ask ? askOrders[i][(int) (p - bestAsk[i])] : 0L)
                    .int64(COL_VOLUME, volume[i].getOrDefault(p, 0L))
                    .bool(COL_LAST, p == lastTick[i])
                    .build());
        }
        return rows;
    }

    /** The {@code trades} rows of one symbol that exist (the ring fills as trades print). */
    Map<String, FieldMap> tradeRows(final int i) {
        final Map<String, FieldMap> rows = new LinkedHashMap<>();
        for (int slot = 0; slot < history; slot++) {
            if (ring[i][slot] != null) {
                rows.put(tradeKey(symbols[i], slot), ring[i][slot]);
            }
        }
        return rows;
    }

    /** The last trade's price in ticks, or before the first trade the start price (#302). */
    long lastPriceTicks(final int i) {
        return lastTick[i] >= 0 ? lastTick[i] : startTick[i];
    }

    /** The resting size at the best bid (the {@code prices} table's {@code bidSize}, #302). */
    long bestBidSize(final int i) {
        return bidSize[i][0];
    }

    long bestAskSize(final int i) {
        return askSize[i][0];
    }

    String symbol(final int i) {
        return symbols[i];
    }

    /** The model's clock, which stamps every trade's {@code time}: one clock for every projection (#302). */
    long nowMicros() {
        return clockMicros.getAsLong();
    }

    /** A price in ticks as the decimal the tables carry, at scale 2. */
    BigDecimal priceOf(final long ticks) {
        return price(ticks);
    }

    long bestBidTicks(final int i) {
        return bestBid[i];
    }

    long bestAskTicks(final int i) {
        return bestAsk[i];
    }

    /** How many prices hold a volume-at-price entry for symbol {@code i} (bounded; see pruneVolume). */
    int volumePrices(final int i) {
        return volume[i].size();
    }

    /** The largest distance in ticks from symbol {@code i}'s mid to a price holding volume, or 0. */
    long volumeFarthestFromMid(final int i) {
        final long mid = (bestBid[i] + bestAsk[i]) / 2;
        long farthest = 0;
        for (final long price : volume[i].keySet()) {
            farthest = Math.max(farthest, Math.abs(price - mid));
        }
        return farthest;
    }

    /** The most volume-at-price entries one symbol keeps: every price within the range of the mid. */
    static long maxVolumeEntries(final int bookDepth) {
        return 2L * VOLUME_RANGE_DEPTHS * bookDepth + 1;
    }

    /** How many events the market has run. */
    long steps() {
        return steps;
    }

    static String bookKey(final String symbol, final BigDecimal price) {
        return symbol + "|" + price.toPlainString();
    }

    static String tradeKey(final String symbol, final long slot) {
        return symbol + "#" + slot;
    }

    private BigDecimal price(final long ticks) {
        return BigDecimal.valueOf(ticks).multiply(tick).setScale(PRICE_SCALE, RoundingMode.UNNECESSARY);
    }

    /** The best ask emptied: the next level becomes best, and a new level joins at the back. */
    private void popAsk(final int i) {
        shiftOut(askSize[i], askOrders[i]);
        bestAsk[i]++;
    }

    private void popBid(final int i) {
        shiftOut(bidSize[i], bidOrders[i]);
        bestBid[i]--;
    }

    /** A new best ask one tick inside the spread; the deepest ask leaves the book. Needs a spread > 1. */
    private void pushAsk(final int i) {
        shiftIn(askSize[i], askOrders[i]);
        bestAsk[i]--;
    }

    private void pushBid(final int i) {
        shiftIn(bidSize[i], bidOrders[i]);
        bestBid[i]++;
    }

    private void shiftOut(final long[] sizes, final long[] counts) {
        System.arraycopy(sizes, 1, sizes, 0, depth - 1);
        System.arraycopy(counts, 1, counts, 0, depth - 1);
        sizes[depth - 1] = lots(MAX_LEVEL_LOTS);
        counts[depth - 1] = orders();
    }

    private void shiftIn(final long[] sizes, final long[] counts) {
        System.arraycopy(sizes, 0, sizes, 1, depth - 1);
        System.arraycopy(counts, 0, counts, 1, depth - 1);
        sizes[0] = lots(MAX_LEVEL_LOTS);
        counts[0] = orders();
    }

    /** Keep volume-at-price bounded: drop prices more than {@code 10 × depth} ticks from the mid. */
    private void pruneVolume(final int i) {
        final long mid = (bestBid[i] + bestAsk[i]) / 2;
        final long range = (long) VOLUME_RANGE_DEPTHS * depth;
        final Iterator<Long> prices = volume[i].keySet().iterator();
        while (prices.hasNext()) {
            if (Math.abs(prices.next() - mid) > range) {
                prices.remove();
            }
        }
    }

    private long lots(final int max) {
        return LOT * (1 + rnd.nextInt(max));
    }

    private long orders() {
        return 1L + rnd.nextInt(MAX_ORDERS);
    }
}
