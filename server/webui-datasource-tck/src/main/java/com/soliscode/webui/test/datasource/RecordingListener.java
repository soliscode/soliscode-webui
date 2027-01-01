/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.datasource;

import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

/**
 * Thread-safe {@link SubscriptionListener} that records every callback for TCK assertions, and can
 * be configured to throw on its first delivery to exercise host error-containment.
 *
 * <p>Keys and FIELDS are both retained (#210). The key lists answer "how many, and which" and the
 * field lists answer "and what was in them" — needed by the scoped-row cases, which must assert over a
 * RECORDED list rather than through {@link #awaitTotal}, which only counts callbacks and returns as soon
 * as the count is reached, so it says nothing about what the rows held.
 *
 * <p>{@link #deliveries()} adds the ORDER (#239), which the per-kind lists cannot express. Whether a
 * patch is legitimate depends on whether its key was already held, and that is a question about
 * sequence: two lists can say an upsert and a patch both happened to key {@code k} without saying
 * which came first. A kit that guessed would either demand a scope a patch need not carry, or pass a
 * plugin whose insert-shaped patch production drops.
 */
public final class RecordingListener implements SubscriptionListener {

    /** Which callback a {@link Delivery} was. */
    public enum Kind {
        /** {@link SubscriptionListener#onRecord}: a full row upsert. */
        RECORD,
        /** {@link SubscriptionListener#onPatch}: a partial update carrying only the changed fields. */
        PATCH,
        /** {@link SubscriptionListener#onDelete}: a row removal. */
        DELETE,
        /** {@link SubscriptionListener#onClear}: every row dropped. */
        CLEAR
    }

    /**
     * One callback, in arrival order.
     *
     * @param kind   which callback this was
     * @param key    the row the callback named; {@code RecordKey.of("")} for {@code CLEAR}, which names none
     * @param fields the row for {@code RECORD}, the changed subset for {@code PATCH}, and empty for
     *               {@code DELETE}/{@code CLEAR}, neither of which carries any
     */
    public record Delivery(Kind kind, RecordKey key, FieldMap fields) { }


    private final List<RecordKey> records = new CopyOnWriteArrayList<>();
    private final List<RecordKey> patches = new CopyOnWriteArrayList<>();
    private final List<RecordKey> deletes = new CopyOnWriteArrayList<>();
    private final List<Map.Entry<RecordKey, FieldMap>> upserts = new CopyOnWriteArrayList<>();
    private final List<Map.Entry<RecordKey, FieldMap>> patched = new CopyOnWriteArrayList<>();
    private final List<Delivery> ordered = new CopyOnWriteArrayList<>();
    private final Object monitor = new Object();

    private volatile boolean throwOnNext;
    private final AtomicInteger clears = new AtomicInteger();
    private final AtomicInteger total = new AtomicInteger();

    /** Creates a listener that records every callback and never throws. */
    public RecordingListener() {
        this(false);
    }

    /**
     * Creates a listener that records every callback, optionally throwing once to exercise host
     * error-containment.
     *
     * @param throwOnFirstDelivery {@code true} to throw an {@link IllegalStateException} from the first
     *                             {@code onRecord}/{@code onPatch}/{@code onDelete} after recording it (that
     *                             delivery is then not counted by {@link #totalDeliveries()}); {@code false}
     *                             never to throw
     */
    public RecordingListener(final boolean throwOnFirstDelivery) {
        this.throwOnNext = throwOnFirstDelivery;
    }

    @Override
    public void onRecord(final RecordKey key, final FieldMap fields) {
        records.add(key);
        upserts.add(new AbstractMap.SimpleImmutableEntry<>(key, fields));
        ordered.add(new Delivery(Kind.RECORD, key, fields));
        delivered();
    }

    @Override
    public void onPatch(final RecordKey key, final FieldMap changed) {
        patches.add(key);
        patched.add(new AbstractMap.SimpleImmutableEntry<>(key, changed));
        ordered.add(new Delivery(Kind.PATCH, key, changed));
        delivered();
    }

    @Override
    public void onDelete(final RecordKey key) {
        deletes.add(key);
        ordered.add(new Delivery(Kind.DELETE, key, FieldMap.empty()));
        delivered();
    }

    @Override
    public void onClear() {
        ordered.add(new Delivery(Kind.CLEAR, RecordKey.of(""), FieldMap.empty()));
        clears.incrementAndGet();
    }

    private void delivered() {
        if (throwOnNext) {
            throwOnNext = false;
            throw new IllegalStateException("induced listener failure (containment test)");
        }
        synchronized (monitor) {
            total.incrementAndGet();
            monitor.notifyAll();
        }
    }

    /**
     * Blocks until at least {@code min} record/patch/delete callbacks land, or the timeout lapses.
     *
     * <p>Clears are not counted, nor is the delivery that threw on the induced-failure path.
     *
     * @param min           the number of counted deliveries to wait for; zero or less returns at once
     * @param timeoutMillis the longest to wait, in milliseconds
     * @return {@code true} if the count reached {@code min}, {@code false} if the timeout lapsed first
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public boolean awaitTotal(final int min, final long timeoutMillis) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        synchronized (monitor) {
            while (total.get() < min) {
                final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
                if (remaining <= 0) {
                    return false;
                }
                monitor.wait(remaining);
            }
            return true;
        }
    }

    /**
     * The number of counted deliveries so far.
     *
     * @return the record/patch/delete callbacks that completed, excluding clears and the induced failure
     */
    public int totalDeliveries() {
        return total.get();
    }

    /**
     * The number of {@code onClear} callbacks so far.
     *
     * @return how many times the plugin cleared the stream
     */
    public int clears() {
        return clears.get();
    }

    /**
     * The keys of every {@code onRecord}, in arrival order.
     *
     * @return an immutable snapshot of the upserted keys, duplicates kept
     */
    public List<RecordKey> records() {
        return List.copyOf(records);
    }

    /**
     * The keys of every {@code onPatch}, in arrival order.
     *
     * @return an immutable snapshot of the patched keys, duplicates kept
     */
    public List<RecordKey> patches() {
        return List.copyOf(patches);
    }

    /**
     * The keys of every {@code onDelete}, in arrival order.
     *
     * @return an immutable snapshot of the deleted keys, duplicates kept
     */
    public List<RecordKey> deletes() {
        return List.copyOf(deletes);
    }

    /**
     * Every {@code onRecord} as (key, fields) — a full row, so every scope column is present.
     *
     * @return an immutable snapshot of the upserts, in arrival order
     */
    public List<Map.Entry<RecordKey, FieldMap>> upserts() {
        return List.copyOf(upserts);
    }

    /**
     * Every {@code onPatch} as (key, changed).
     *
     * <p>A patch carries only what moved, so a scope column may legitimately be ABSENT from one — the
     * reader must check the columns a patch actually carries and no others. Asserting on an absent
     * column here would redden a plugin that is behaving correctly.
     *
     * @return an immutable snapshot of the patches, in arrival order
     */
    public List<Map.Entry<RecordKey, FieldMap>> patched() {
        return List.copyOf(patched);
    }

    /**
     * Every callback in ARRIVAL ORDER — what a per-key replay needs (#239).
     *
     * <p>Recorded before {@code delivered()}, which may throw on the induced-failure path, so the
     * order here is the order the listener saw rather than the order it survived.
     *
     * @return an immutable snapshot of every callback, clears included, in arrival order
     */
    public List<Delivery> deliveries() {
        return List.copyOf(ordered);
    }
}
