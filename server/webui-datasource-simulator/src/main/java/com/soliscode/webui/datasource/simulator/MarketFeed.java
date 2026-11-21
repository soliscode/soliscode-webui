/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

/**
 * Streams one {@link OrderBookMarket} as the {@code book} and {@code trades} tables (#294) and, with the
 * plugin's {@code pricesFromBook}, as the modelled symbols' {@code prices} and {@code ohlc-bars} rows
 * (#302): four projections of one market, emitted in one pass per event.
 *
 * <p>Everything happens under one lock: registering, closing, and every tick's deliveries. So a tick
 * never interleaves with a subscribe or a close, the feed's own deliveries are never concurrent, and
 * nothing is delivered once {@link Subscription#close()} has returned. (A {@code prices} or
 * {@code ohlc-bars} listener also receives the plugin's walk for the unmodelled symbols, on another
 * thread; their keys are disjoint, which is all the SPI asks.)
 *
 * <p>A subscriber is synced on the next tick, never inside {@code subscribe}, so a listener that throws
 * on its first callback cannot fail the subscribe call. A {@code book} or {@code trades} sync is
 * {@code onClear}, then every current row, and it is how EVERY such subscriber starts, not only one that
 * failed (a {@code prices} or {@code ohlc-bars} sync sends its full rows with no clear, see
 * {@code syncSymbolRows}): the host's cache outlives a
 * stream and a plugin instance ({@code SourceRuntime}), and closing an unscoped stream evicts nothing,
 * so a new stream may face rows from an earlier one: book prices the market has since left, or trades
 * a restarted instance's empty ring no longer has. A listener that throws is synced again on the
 * following tick, the whole clear-and-image sequence. Both of those tables are unscoped, so the
 * clear is allowed.
 *
 * <p>The market ticks only while someone is subscribed; it pauses when the last subscriber leaves and
 * resumes where it stopped.
 */
final class MarketFeed {

    /** Which table a subscriber reads. */
    enum Table { BOOK, TRADES, PRICES, OHLC }

    /** The OHLC bucket width when none is given: the plugin's default {@code barIntervalMs}. */
    private static final long DEFAULT_BAR_INTERVAL_MICROS = 60_000_000L;

    private final Object lock = new Object();
    private final OrderBookMarket market;
    private final Scheduler scheduler;
    private final Duration period;
    private final int eventsPerTick;
    private final System.Logger log;

    /** The book rows as of the last event, per symbol: what a synced subscriber holds. */
    private final List<Map<String, FieldMap>> book = new ArrayList<>();
    /** The {@code prices} row and the current {@code ohlc-bars} bar, per symbol, as of the last event. */
    private final FieldMap[] prices;
    private final FieldMap[] bars;
    private final long barIntervalMicros;
    private final List<Tap> taps = new ArrayList<>();
    private @Nullable ScheduledHandle handle;   // null while no tick is scheduled
    private boolean stopped;

    MarketFeed(final OrderBookMarket orderBookMarket, final Scheduler tickScheduler, final Duration tickPeriod,
            final int events, final System.Logger logger) {
        this(orderBookMarket, tickScheduler, tickPeriod, events, logger, DEFAULT_BAR_INTERVAL_MICROS);
    }

    MarketFeed(final OrderBookMarket orderBookMarket, final Scheduler tickScheduler, final Duration tickPeriod,
            final int events, final System.Logger logger, final long barMicros) {
        this.market = orderBookMarket;
        this.scheduler = tickScheduler;
        this.period = tickPeriod;
        this.eventsPerTick = events;
        this.log = logger;
        this.barIntervalMicros = barMicros;
        final int count = market.instrumentCount();
        this.prices = new FieldMap[count];
        this.bars = new FieldMap[count];
        final long now = market.nowMicros();
        for (int i = 0; i < count; i++) {
            book.add(market.bookRows(i));
            prices[i] = pricesRow(i, now);
            // The first bar starts now, at the start price with volume 0: a doji until the first trade.
            final BigDecimal start = market.priceOf(market.lastPriceTicks(i));
            bars[i] = barRow(market.symbol(i), bucket(now), start, start, start, start, 0L);
        }
    }

    /**
     * The price to fill a market order at (#302): the best ask for a buy, the best bid for a sell, read
     * under the lock. The order is the user's own, so it takes no liquidity from the model.
     */
    BigDecimal fillPrice(final int i, final boolean buy) {
        synchronized (lock) {
            return market.priceOf(buy ? market.bestAskTicks(i) : market.bestBidTicks(i));
        }
    }

    Subscription subscribe(final Table table, final SubscriptionListener listener) {
        final Tap tap = new Tap(table, Objects.requireNonNull(listener, "listener"));
        synchronized (lock) {
            if (stopped) {
                throw new IllegalStateException("the market feed is stopped");
            }
            taps.add(tap);
            if (handle == null) {
                handle = scheduler.scheduleAtFixedRate(this::tick, Duration.ZERO, period);
            }
        }
        return tap;
    }

    /** Stop for good: cancel the tick and drop every subscriber (the plugin is stopping). */
    void stop() {
        synchronized (lock) {
            stopped = true;
            for (final Tap tap : taps) {
                tap.closed = true;
            }
            taps.clear();
            cancelTick();
        }
    }

    private void close(final Tap tap) {
        synchronized (lock) {
            // The lock is reentrant, so a listener may close from inside a callback: the flag stops the
            // delivery loop reaching it again, and the loops iterate a copy, so removal cannot break them.
            tap.closed = true;
            taps.remove(tap);
            if (taps.isEmpty()) {
                cancelTick();
            }
        }
    }

    private void cancelTick() {
        if (handle != null) {
            handle.cancel();
            handle = null;
        }
    }

    /** One tick: sync whoever needs it, then advance the market and deliver each event's changes. */
    void tick() {
        synchronized (lock) {
            // A run already in flight when the last subscriber closed must not advance the market:
            // the event sequence is the seed's, so an event nobody sees would be lost from it.
            if (stopped || taps.isEmpty()) {
                return;
            }
            for (final Tap tap : List.copyOf(taps)) {
                if (!tap.synced && !tap.closed) {
                    sync(tap);
                }
            }
            for (int e = 0; e < eventsPerTick; e++) {
                // Again before every event: the last subscriber may have closed (or stopped the feed)
                // from inside a callback of this tick, and the market must pause the moment it does.
                if (stopped || taps.isEmpty()) {
                    return;
                }
                final EventChanges changes = step();
                for (final Tap tap : List.copyOf(taps)) {
                    if (!tap.synced || tap.closed) {
                        continue;
                    }
                    try {
                        deliver(tap, changes);
                    } catch (final RuntimeException failure) {
                        failed(tap, failure);
                    }
                }
            }
        }
    }

    /**
     * What one market event changed, in each table's terms: the book's deltas, the trade (null for a book
     * change), and the {@code prices} and {@code ohlc-bars} patches (null when unchanged).
     */
    private record EventChanges(OrderBookMarket.Event event, List<Delta> bookDeltas, @Nullable FieldMap trade,
            @Nullable FieldMap pricesPatch, @Nullable FieldMap barPatch, RecordKey symbolKey) {
    }

    /** Advance the market one event and update the projections, whoever is subscribed. */
    private EventChanges step() {
        final OrderBookMarket.Event event = market.step();
        final int i = event.symbol();
        final List<Delta> bookDeltas = diffBook(i);
        // The projections update on every event, whoever is subscribed, so a later sync is current.
        final @Nullable FieldMap trade = event.trade();
        final @Nullable FieldMap pricesPatch = diffPrices(i, trade);
        final @Nullable FieldMap barPatch = trade == null ? null : nextBar(i, trade);
        return new EventChanges(event, bookDeltas, trade, pricesPatch, barPatch, RecordKey.of(market.symbol(i)));
    }

    /** Deliver one event's changes to a synced subscriber, in its table's terms. */
    private static void deliver(final Tap tap, final EventChanges changes) {
        switch (tap.table) {
            case BOOK -> {
                for (final Delta delta : changes.bookDeltas()) {
                    if (tap.closed) {
                        break;
                    }
                    delta.deliver(tap.listener);
                }
            }
            case TRADES -> {
                final @Nullable FieldMap trade = changes.trade();
                if (trade != null) {
                    tap.listener.onRecord(RecordKey.of(Objects.requireNonNull(changes.event().tradeKey(),
                            "a trade event carries its key: step() sets both")), trade);
                }
            }
            case PRICES -> {
                final @Nullable FieldMap pricesPatch = changes.pricesPatch();
                if (pricesPatch != null) {
                    tap.listener.onPatch(changes.symbolKey(), pricesPatch);
                }
            }
            case OHLC -> {
                final @Nullable FieldMap barPatch = changes.barPatch();
                if (barPatch != null) {
                    tap.listener.onPatch(changes.symbolKey(), barPatch);
                }
            }
            default -> throw new IllegalStateException("unknown table " + tap.table);
        }
    }

    /**
     * Sync a subscriber. For {@code book} and {@code trades}: clear it, then send it every current row, one
     * row per instrument in turn ({@code prices} and {@code ohlc-bars} go to {@link #syncSymbolRows}). The host may
     * show a client any prefix of this, so instruments are interleaved: with two or more, every prefix
     * holds two symbols or is a single ask row, and never looks like one instrument's whole book.
     */
    private void sync(final Tap tap) {
        if (tap.table == Table.PRICES || tap.table == Table.OHLC) {
            syncSymbolRows(tap);
            return;
        }
        try {
            tap.listener.onClear();
            final List<Iterator<Map.Entry<String, FieldMap>>> symbols = new ArrayList<>();
            for (int i = 0; i < market.instrumentCount(); i++) {
                final Map<String, FieldMap> rows = tap.table == Table.BOOK ? book.get(i) : market.tradeRows(i);
                symbols.add(rows.entrySet().iterator());
            }
            boolean sent = true;
            while (sent) {
                sent = false;
                for (final Iterator<Map.Entry<String, FieldMap>> rows : symbols) {
                    if (tap.closed) {
                        return;
                    }
                    if (rows.hasNext()) {
                        final Map.Entry<String, FieldMap> row = rows.next();
                        tap.listener.onRecord(RecordKey.of(row.getKey()), row.getValue());
                        sent = true;
                    }
                }
            }
            tap.synced = true;
        } catch (final RuntimeException failure) {
            failed(tap, failure);
        }
    }

    /**
     * A {@code prices} or {@code ohlc-bars} sync (#302): every modelled symbol's full row, and NO clear.
     * The keys are the fixed symbols, so a full row replaces any stale one, and a clear would also wipe
     * the rows of the plugin's walk for the unmodelled symbols, which this feed does not own.
     */
    private void syncSymbolRows(final Tap tap) {
        try {
            final FieldMap[] rows = tap.table == Table.PRICES ? prices : bars;
            for (int i = 0; i < rows.length; i++) {
                if (tap.closed) {
                    return;
                }
                tap.listener.onRecord(RecordKey.of(market.symbol(i)), rows[i]);
            }
            tap.synced = true;
        } catch (final RuntimeException failure) {
            failed(tap, failure);
        }
    }

    /**
     * Symbol {@code i}'s {@code prices} row after an event: the changed columns and {@code lastUpdate}, or
     * null when the price and best sizes did not change. A trade stamps it with the trade's own time.
     *
     * @param trade the event's trade, or null when the event was a book change
     */
    private @Nullable FieldMap diffPrices(final int i, final @Nullable FieldMap trade) {
        final long now = trade != null ? longOf(trade, OrderBookMarket.COL_TIME) : market.nowMicros();
        final FieldMap next = pricesRow(i, now);
        final FieldMap old = prices[i];
        if (sameQuote(old, next)) {
            return null;
        }
        prices[i] = next;
        // Always with lastUpdate: the clock is in whole milliseconds, so two changes in one millisecond
        // would otherwise send a patch without it.
        final FieldMap.Builder patch = FieldMap.builder();
        changed(old, next).columns().forEach(column -> patch.put(column, valueOf(next, column)));
        patch.put(MarketSimulatorPlugin.COL_LAST_UPDATE, valueOf(next, MarketSimulatorPlugin.COL_LAST_UPDATE));
        return patch.build();
    }

    private static boolean sameQuote(final FieldMap a, final FieldMap b) {
        return Objects.equals(a.get(MarketSimulatorPlugin.COL_PRICE), b.get(MarketSimulatorPlugin.COL_PRICE))
                && Objects.equals(a.get(MarketSimulatorPlugin.COL_BID_SIZE), b.get(MarketSimulatorPlugin.COL_BID_SIZE))
                && Objects.equals(a.get(MarketSimulatorPlugin.COL_ASK_SIZE), b.get(MarketSimulatorPlugin.COL_ASK_SIZE));
    }

    private FieldMap pricesRow(final int i, final long now) {
        return FieldMap.builder()
                .string(MarketSimulatorPlugin.COL_SYMBOL, market.symbol(i))
                .decimal(MarketSimulatorPlugin.COL_PRICE, market.priceOf(market.lastPriceTicks(i)))
                .int64(MarketSimulatorPlugin.COL_BID_SIZE, market.bestBidSize(i))
                .int64(MarketSimulatorPlugin.COL_ASK_SIZE, market.bestAskSize(i))
                .int64(MarketSimulatorPlugin.COL_LAST_UPDATE, now)
                .build();
    }

    /**
     * Fold a trade into symbol {@code i}'s current bar, by the trade's own time (#302). A trade in the
     * bar's bucket extends it (high, low, close, volume); one in any other bucket, later or earlier,
     * rolls it: a new {@code barStart} with {@code open = high = low = close} at the trade's price.
     */
    private FieldMap nextBar(final int i, final FieldMap trade) {
        final FieldMap bar = bars[i];
        final BigDecimal price = decimalOf(trade, OrderBookMarket.COL_PRICE);
        final long size = longOf(trade, OrderBookMarket.COL_SIZE);
        final long bucket = bucket(longOf(trade, OrderBookMarket.COL_TIME));
        final boolean rolls = bucket != longOf(bar, MarketSimulatorPlugin.COL_OHLC_BAR_START);
        final FieldMap next;
        if (rolls) {
            next = barRow(market.symbol(i), bucket, price, price, price, price, size);
        } else {
            next = barRow(market.symbol(i), bucket, decimalOf(bar, MarketSimulatorPlugin.COL_OHLC_OPEN),
                    decimalOf(bar, MarketSimulatorPlugin.COL_OHLC_HIGH).max(price),
                    decimalOf(bar, MarketSimulatorPlugin.COL_OHLC_LOW).min(price), price,
                    longOf(bar, MarketSimulatorPlugin.COL_OHLC_VOLUME) + size);
        }
        bars[i] = next;
        // A roll sends the whole new bar, as the walk does: a client upserts candles by barStart, and a
        // column equal to the old bar's would otherwise be left out of the patch.
        return rolls ? next : changed(bar, next);
    }

    // The feed reads only rows it built itself (pricesRow, barRow, OrderBookMarket's trade), and each of
    // those sets every column it reads back; a FieldMap holds no null values.
    private static Object valueOf(final FieldMap row, final String column) {
        return Objects.requireNonNull(row.get(column), () -> "the feed's own rows always carry " + column);
    }

    private static long longOf(final FieldMap row, final String column) {
        return Objects.requireNonNull(row.getLong(column), () -> "the feed's own rows always carry " + column);
    }

    private static BigDecimal decimalOf(final FieldMap row, final String column) {
        return Objects.requireNonNull(row.getDecimal(column), () -> "the feed's own rows always carry " + column);
    }

    private long bucket(final long micros) {
        return Math.floorDiv(micros, barIntervalMicros) * barIntervalMicros;
    }

    private static FieldMap barRow(final String symbol, final long barStart, final BigDecimal open,
            final BigDecimal high, final BigDecimal low, final BigDecimal close, final long volume) {
        return FieldMap.builder()
                .string(MarketSimulatorPlugin.COL_SYMBOL, symbol)
                .int64(MarketSimulatorPlugin.COL_OHLC_BAR_START, barStart)
                .decimal(MarketSimulatorPlugin.COL_OHLC_OPEN, open)
                .decimal(MarketSimulatorPlugin.COL_OHLC_HIGH, high)
                .decimal(MarketSimulatorPlugin.COL_OHLC_LOW, low)
                .decimal(MarketSimulatorPlugin.COL_OHLC_CLOSE, close)
                .int64(MarketSimulatorPlugin.COL_OHLC_VOLUME, volume)
                .build();
    }

    private void failed(final Tap tap, final RuntimeException failure) {
        tap.synced = false;
        if (!tap.warned) {
            // Once per subscriber: a listener that always throws would otherwise log every tick.
            tap.warned = true;
            log.log(System.Logger.Level.WARNING,
                    "market " + tap.table + " listener failed; it is resynced on the next tick", failure);
        }
    }

    /** The changes to symbol {@code i}'s book rows since the last event, and record the new rows. */
    private List<Delta> diffBook(final int i) {
        final Map<String, FieldMap> before = book.get(i);
        final Map<String, FieldMap> after = market.bookRows(i);
        final List<Delta> deltas = new ArrayList<>();
        for (final Map.Entry<String, FieldMap> row : after.entrySet()) {
            final FieldMap old = before.get(row.getKey());
            if (old == null) {
                deltas.add(new Delta(row.getKey(), row.getValue(), null));
            } else if (!old.equals(row.getValue())) {
                deltas.add(new Delta(row.getKey(), null, changed(old, row.getValue())));
            }
        }
        // Deletes last: mid-event the symbol holds the union of its old and new rows, never fewer, so
        // it cannot vanish from a client's view and leave another symbol looking like the only book.
        // Defence in depth, not pinned by a test: today a best price moves at most one tick an event,
        // so the old and new windows always share a row (deletes first also passes MarketFeedTest).
        for (final String key : before.keySet()) {
            if (!after.containsKey(key)) {
                deltas.add(new Delta(key, null, null));
            }
        }
        book.set(i, after);
        return deltas;
    }

    private static FieldMap changed(final FieldMap old, final FieldMap now) {
        final Map<String, Object> fields = new LinkedHashMap<>();
        for (final String column : now.columns()) {
            final Object value = valueOf(now, column);
            if (!Objects.equals(old.get(column), value)) {
                fields.put(column, value);
            }
        }
        final FieldMap.Builder builder = FieldMap.builder();
        fields.forEach(builder::put);
        return builder.build();
    }

    /** One row change: an insert ({@code row}), a patch ({@code patch}), or a delete (neither). */
    private record Delta(String key, @Nullable FieldMap row, @Nullable FieldMap patch) {

        void deliver(final SubscriptionListener listener) {
            final RecordKey recordKey = RecordKey.of(key);
            if (row != null) {
                listener.onRecord(recordKey, row);
            } else if (patch != null) {
                listener.onPatch(recordKey, patch);
            } else {
                listener.onDelete(recordKey);
            }
        }
    }

    /** A subscriber. Its mutable state is read and written only under the feed's lock. */
    private final class Tap implements Subscription {

        private final Table table;
        private final SubscriptionListener listener;
        private boolean synced;
        private boolean warned;
        private boolean closed;

        Tap(final Table subscribedTable, final SubscriptionListener subscriber) {
            this.table = subscribedTable;
            this.listener = subscriber;
        }

        @Override
        public void close() {
            MarketFeed.this.close(this);
        }
    }
}
