/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The command-fed blotter (M7.25): an accepted {@code cmd.order} appends an order root and streams its
 * fills (execution children + order-row patches), notifying on full fill; a late subscriber replays the
 * book roots-before-children. An inline scheduler runs each scheduled fill synchronously, so the whole
 * sequence is asserted deterministically without any real-time waiting.
 */
class MarketSimulatorBlotterTest {

    private static final ScheduledHandle NOOP_HANDLE = new ScheduledHandle() {
        @Override
        public void cancel() {
            // no-op
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    /** Runs one-shot scheduled work inline so fills complete within {@code execute}. */
    private static final Scheduler INLINE = new Scheduler() {
        @Override
        public void execute(final Runnable task) {
            task.run();
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            task.run();
            return NOOP_HANDLE;
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            return NOOP_HANDLE;
        }
    };

    private record Event(String type, RecordKey key, FieldMap fields) {
    }

    private static final class CapturingListener implements SubscriptionListener {
        private final List<Event> events = new ArrayList<>();

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            events.add(new Event("record", key, fields));
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            events.add(new Event("patch", key, changed));
        }

        @Override
        public void onDelete(final RecordKey key) {
            events.add(new Event("delete", key, null));
        }

        @Override
        public void onClear() {
            events.add(new Event("clear", null, null));
        }
    }

    private static final class NoopCallback implements CommandCallback {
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

    private static MarketSimulatorPlugin started(final BiConsumer<String, NotificationSpec> raiser,
            final Map<String, String> config) {
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        plugin.init(new SimplePluginContext("prices-sim", config, INLINE, raiser));
        plugin.start();
        return plugin;
    }

    private static CommandRequest order(final long qty) {
        return new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "AAPL").int64("qty", qty).build(),
                Map.of(), Duration.ofSeconds(2));
    }

    private static TableSpec blotterSpec() {
        return TableSpec.of(MarketSimulatorPlugin.BLOTTER_TABLE, List.of(MarketSimulatorPlugin.COL_ID));
    }

    private static List<Event> records(final CapturingListener listener) {
        return listener.events.stream().filter(e -> e.type().equals("record")).toList();
    }

    @Test
    void acceptedOrderStreamsFillsAndNotifiesOnFull() {
        final List<NotificationSpec> raised = new ArrayList<>();
        final CapturingListener listener = new CapturingListener();
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> raised.add(spec), Map.of("fillsPerOrder", "3", "fillDelayMs", "1"));
        plugin.subscribe(blotterSpec(), listener);

        plugin.execute(order(30L), new NoopCallback());

        // The order root arrives first, with parent="" (a hierarchy root) and the ordered qty.
        final Event root = listener.events.get(0);
        assertEquals("record", root.type());
        assertEquals("", root.fields().getString(MarketSimulatorPlugin.COL_PARENT));
        assertEquals("order", root.fields().getString(MarketSimulatorPlugin.COL_KIND));
        assertEquals("AAPL", root.fields().getString(MarketSimulatorPlugin.COL_SYMBOL));
        assertEquals(30L, root.fields().getLong(MarketSimulatorPlugin.COL_QTY).longValue());
        final String orderId = root.fields().getString(MarketSimulatorPlugin.COL_ID);

        // Three execution children, each parented to the order id.
        final List<Event> execs = records(listener).stream()
                .filter(e -> "exec".equals(e.fields().getString(MarketSimulatorPlugin.COL_KIND))).toList();
        assertEquals(3, execs.size());
        execs.forEach(e -> assertEquals(orderId, e.fields().getString(MarketSimulatorPlugin.COL_PARENT)));
        assertEquals(30L, execs.stream()
                .mapToLong(e -> e.fields().getLong(MarketSimulatorPlugin.COL_QTY)).sum());

        // The order row is patched to FILLED with the full filled qty.
        final Event lastPatch = listener.events.stream()
                .filter(e -> e.type().equals("patch") && e.key().value().equals(orderId))
                .reduce((first, second) -> second).orElseThrow();
        assertEquals("FILLED", lastPatch.fields().getString(MarketSimulatorPlugin.COL_STATUS));
        assertEquals(30L, lastPatch.fields().getLong(MarketSimulatorPlugin.COL_FILLED).longValue());

        // Exactly one fill notification (SUCCESS / notification.fill), on completion.
        assertEquals(1, raised.size());
        assertEquals(NotificationSeverity.SUCCESS, raised.get(0).severity());
        assertEquals("notification.fill", raised.get(0).eventClass());
    }

    @Test
    void aLimitOrderIsRecordedAtItsPriceAndFillsThere() {
        // The depth ladder's click to trade (#300): cmd.limitOrder must place an order, not just ack.
        final CapturingListener listener = new CapturingListener();
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> { }, Map.of("fillsPerOrder", "2", "fillDelayMs", "1"));
        plugin.subscribe(blotterSpec(), listener);
        final BigDecimal limit = new BigDecimal("123.45");

        plugin.execute(new CommandRequest("cmd.limitOrder", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "SIM00007").string("side", "SELL")
                        .decimal("price", limit).int64("qty", 100L).build(),
                Map.of(), Duration.ofSeconds(2)), new NoopCallback());

        final Event root = listener.events.get(0);
        assertEquals("order", root.fields().getString(MarketSimulatorPlugin.COL_KIND));
        assertEquals("SIM00007", root.fields().getString(MarketSimulatorPlugin.COL_SYMBOL));
        assertEquals("SELL", root.fields().getString(MarketSimulatorPlugin.COL_SIDE));
        assertEquals(0, limit.compareTo(root.fields().getDecimal(MarketSimulatorPlugin.COL_PRICE)));
        final List<Event> execs = records(listener).stream()
                .filter(e -> "exec".equals(e.fields().getString(MarketSimulatorPlugin.COL_KIND))).toList();
        assertEquals(2, execs.size());
        execs.forEach(e -> assertEquals(0,
                limit.compareTo(e.fields().getDecimal(MarketSimulatorPlugin.COL_PRICE))));
    }

    @Test
    void aMarketOrderIgnoresAnUndeclaredPrice() {
        // cmd.order declares no price; one sent anyway (a raw client: the router forwards it) must not
        // turn the order into a limit order at a price of the client's choosing.
        final CapturingListener listener = new CapturingListener();
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> { }, Map.of("fillsPerOrder", "2", "fillDelayMs", "1"));
        plugin.subscribe(blotterSpec(), listener);
        final BigDecimal injected = new BigDecimal("0.01");

        plugin.execute(new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "AAPL").decimal("price", injected)
                        .int64("qty", 10L).build(),
                Map.of(), Duration.ofSeconds(2)), new NoopCallback());

        assertEquals(3, records(listener).size()); // the order and its two fills, all recorded
        records(listener).forEach(e -> assertNotEquals(0,
                injected.compareTo(e.fields().getDecimal(MarketSimulatorPlugin.COL_PRICE))));
    }

    /**
     * An order that carries no symbol is booked under {@code ?}, and one whose side is empty (as one that
     * carries none) records the default BUY; a SELL is recorded as sent.
     */
    @Test
    void anOrderWithNoSymbolOrAnEmptySideIsBookedWithTheDefaults() {
        final CapturingListener listener = new CapturingListener();
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> { }, Map.of("fillsPerOrder", "1", "fillDelayMs", "1"));
        plugin.subscribe(blotterSpec(), listener);

        plugin.execute(new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().int64("qty", 5L).build(), Map.of(), Duration.ofSeconds(2)), new NoopCallback());
        plugin.execute(new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "AAPL").string("side", "").int64("qty", 5L).build(),
                Map.of(), Duration.ofSeconds(2)), new NoopCallback());
        plugin.execute(new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "AAPL").string("side", "SELL").int64("qty", 5L).build(),
                Map.of(), Duration.ofSeconds(2)), new NoopCallback());

        final List<FieldMap> roots = records(listener).stream().map(Event::fields)
                .filter(f -> "order".equals(f.getString(MarketSimulatorPlugin.COL_KIND))).toList();
        assertEquals(3, roots.size());
        assertEquals("?", roots.get(0).getString(MarketSimulatorPlugin.COL_SYMBOL));
        assertEquals("BUY", roots.get(0).getString(MarketSimulatorPlugin.COL_SIDE));
        assertEquals("AAPL", roots.get(1).getString(MarketSimulatorPlugin.COL_SYMBOL));
        assertEquals("BUY", roots.get(1).getString(MarketSimulatorPlugin.COL_SIDE));
        assertEquals("SELL", roots.get(2).getString(MarketSimulatorPlugin.COL_SIDE));
    }

    @Test
    void lateSubscriberReplaysBookRootsBeforeChildren() {
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> { }, Map.of("fillsPerOrder", "2", "fillDelayMs", "1"));
        plugin.execute(order(20L), new NoopCallback()); // two orders accumulate in the book with no listener
        plugin.execute(order(20L), new NoopCallback());

        final CapturingListener listener = new CapturingListener();
        plugin.subscribe(blotterSpec(), listener);

        // Replay is records-only and groups each order root immediately before ITS executions (a valid
        // hierarchy pre-order across multiple orders), reflecting the completed state.
        final List<Event> replay = listener.events;
        assertTrue(replay.stream().allMatch(e -> e.type().equals("record")), "replay is records-only");
        assertEquals(6, replay.size(), "2 orders x (1 root + 2 execs)");
        String currentOrder = null;
        int roots = 0;
        for (final Event event : replay) {
            final String kind = event.fields().getString(MarketSimulatorPlugin.COL_KIND);
            if ("order".equals(kind)) {
                currentOrder = event.fields().getString(MarketSimulatorPlugin.COL_ID);
                roots++;
                assertEquals("FILLED", event.fields().getString(MarketSimulatorPlugin.COL_STATUS));
            } else {
                assertEquals("exec", kind);
                assertEquals(currentOrder, event.fields().getString(MarketSimulatorPlugin.COL_PARENT),
                        "an execution replays under the order root that precedes it");
            }
        }
        assertEquals(2, roots, "both order roots replayed");
    }

    @Test
    void closingABlotterSubscriptionStopsDelivery() {
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> { }, Map.of("fillsPerOrder", "1", "fillDelayMs", "1"));
        final CapturingListener listener = new CapturingListener();
        final Subscription sub = plugin.subscribe(blotterSpec(), listener);

        sub.close();
        plugin.execute(order(10L), new NoopCallback());

        assertTrue(listener.events.isEmpty(), "a closed blotter subscription receives nothing");
    }

    @Test
    void capsTheBookAndEmitsDeletesWhenTheOldestOrderIsEvicted() {
        final CapturingListener listener = new CapturingListener();
        // Cap = 2 orders, 1 fill each → a 3rd order evicts the 1st (its exec child + its root).
        final MarketSimulatorPlugin plugin = started((source, spec) -> { },
                Map.of("fillsPerOrder", "1", "fillDelayMs", "1", "maxBlotterOrders", "2"));
        plugin.subscribe(blotterSpec(), listener);

        plugin.execute(order(10L), new NoopCallback()); // 1st order (its id is the eldest)
        final String evictedId = records(listener).get(0).fields().getString(MarketSimulatorPlugin.COL_ID);
        plugin.execute(order(10L), new NoopCallback()); // 2nd
        plugin.execute(order(10L), new NoopCallback()); // 3rd → pushes past the cap, evicts the 1st

        // Eviction emitted a delete for the evicted order's execution child AND its root (so downstream
        // caches release the rows) — children-before-root, and nothing for the retained orders.
        final List<RecordKey> deletes =
                listener.events.stream().filter(e -> e.type().equals("delete")).map(Event::key).toList();
        assertEquals(2, deletes.size(), "the evicted order's exec + root are deleted, nothing else");
        assertTrue(deletes.get(0).value().startsWith(evictedId + "-E"), "exec child deleted first");
        assertEquals(evictedId, deletes.get(1).value(), "then the order root");

        // The book is capped: a fresh subscriber replays exactly 2 order roots, the eldest gone.
        final CapturingListener late = new CapturingListener();
        plugin.subscribe(blotterSpec(), late);
        final long roots = records(late).stream()
                .filter(e -> "order".equals(e.fields().getString(MarketSimulatorPlugin.COL_KIND))).count();
        assertEquals(2, roots, "the book retains at most maxBlotterOrders (2)");
        assertFalse(records(late).stream()
                .anyMatch(e -> evictedId.equals(e.fields().getString(MarketSimulatorPlugin.COL_ID))),
                "the evicted order is no longer replayed");
    }

    @Test
    void aReplayThatThrowsLeavesNoListenerRegistered() {
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> { }, Map.of("fillsPerOrder", "1", "fillDelayMs", "1"));
        plugin.execute(order(10L), new NoopCallback()); // one order in the book for the replay to hit

        // A listener that COUNTS its onRecord calls and rejects the replay (throws on the first). The
        // subscribe propagates the throw and — the fix (register LAST) — never registers it.
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        final SubscriptionListener throwing = new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                calls.incrementAndGet();
                throw new IllegalStateException("listener rejects the replay");
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
                calls.incrementAndGet();
            }

            @Override
            public void onDelete(final RecordKey key) {
                // unused
            }

            @Override
            public void onClear() {
                // unused
            }
        };
        assertThrows(IllegalStateException.class, () -> plugin.subscribe(blotterSpec(), throwing));
        assertEquals(1, calls.get(), "the replay invoked the listener once, then threw");

        // A new order MUST NOT reach the throwing listener — a failed subscribe left NOTHING registered.
        // Had it leaked into blotterListeners (register-first), its onRecord would fire again here (whether
        // or not the emit path swallows the throw), pushing the count past 1.
        try {
            plugin.execute(order(10L), new NoopCallback());
        } catch (final RuntimeException leakedRethrow) {
            // a leaked listener could rethrow through the emit path — either way the count below tells.
        }
        assertEquals(1, calls.get(), "no further delivery: the failed subscribe registered nothing (#94)");
    }

    @Test
    void stopClearsTheBookSoLaterSubscribersSeeAnEmptyBlotter() {
        final MarketSimulatorPlugin plugin =
                started((source, spec) -> { }, Map.of("fillsPerOrder", "2", "fillDelayMs", "1"));
        plugin.execute(order(20L), new NoopCallback());

        plugin.stop();

        final CapturingListener listener = new CapturingListener();
        plugin.subscribe(blotterSpec(), listener);
        assertTrue(listener.events.isEmpty(), "stop() drops the book");
    }
}
