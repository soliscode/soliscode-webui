package com.soliscode.webui.datasource.simulator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

/**
 * Streams one {@link OrderBookMarket} as the {@code book} and {@code trades} tables (#294).
 *
 * <p>Everything happens under one lock: registering, closing, and every tick's deliveries. So a tick
 * never interleaves with a subscribe or a close, deliveries are never concurrent, and nothing is
 * delivered once {@link Subscription#close()} has returned.
 *
 * <p>A subscriber is synced on the next tick, never inside {@code subscribe}, so a listener that throws
 * on its first callback cannot fail the subscribe call. A sync is {@code onClear}, then every current
 * row, and it is how EVERY subscriber starts, not only one that failed: the host's cache outlives a
 * stream and a plugin instance ({@code SourceRuntime}), and closing an unscoped stream evicts nothing,
 * so a new stream may face rows from an earlier one: book prices the market has since left, or trades
 * a restarted instance's empty ring no longer has. A listener that throws is synced again on the
 * following tick, the whole clear-and-image sequence. Both tables are unscoped, so the clear is
 * allowed.
 *
 * <p>The market ticks only while someone is subscribed; it pauses when the last subscriber leaves and
 * resumes where it stopped.
 */
final class MarketFeed {

    /** Which table a subscriber reads. */
    enum Table { BOOK, TRADES }

    private final Object lock = new Object();
    private final OrderBookMarket market;
    private final Scheduler scheduler;
    private final Duration period;
    private final int eventsPerTick;
    private final System.Logger log;

    /** The book rows as of the last event, per symbol: what a synced subscriber holds. */
    private final List<Map<String, FieldMap>> book = new ArrayList<>();
    private final List<Tap> taps = new ArrayList<>();
    private ScheduledHandle handle;
    private boolean stopped;

    MarketFeed(final OrderBookMarket orderBookMarket, final Scheduler tickScheduler, final Duration tickPeriod,
            final int events, final System.Logger logger) {
        this.market = orderBookMarket;
        this.scheduler = tickScheduler;
        this.period = tickPeriod;
        this.eventsPerTick = events;
        this.log = logger;
        for (int i = 0; i < market.instrumentCount(); i++) {
            book.add(market.bookRows(i));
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
                final OrderBookMarket.Event event = market.step();
                final List<Delta> bookDeltas = diffBook(event.symbol());
                for (final Tap tap : List.copyOf(taps)) {
                    if (!tap.synced || tap.closed) {
                        continue;
                    }
                    try {
                        if (tap.table == Table.BOOK) {
                            for (final Delta delta : bookDeltas) {
                                if (tap.closed) {
                                    break;
                                }
                                delta.deliver(tap.listener);
                            }
                        } else if (event.trade() != null) {
                            tap.listener.onRecord(RecordKey.of(event.tradeKey()), event.trade());
                        }
                    } catch (final RuntimeException failure) {
                        failed(tap, failure);
                    }
                }
            }
        }
    }

    /**
     * Clear the subscriber, then send it every current row, one row per instrument in turn. The host may
     * show a client any prefix of this, so instruments are interleaved: with two or more, every prefix
     * holds two symbols or is a single ask row, and never looks like one instrument's whole book.
     */
    private void sync(final Tap tap) {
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
            if (!Objects.equals(old.get(column), now.get(column))) {
                fields.put(column, now.get(column));
            }
        }
        final FieldMap.Builder builder = FieldMap.builder();
        fields.forEach(builder::put);
        return builder.build();
    }

    /** One row change: an insert ({@code row}), a patch ({@code patch}), or a delete (neither). */
    private record Delta(String key, FieldMap row, FieldMap patch) {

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
