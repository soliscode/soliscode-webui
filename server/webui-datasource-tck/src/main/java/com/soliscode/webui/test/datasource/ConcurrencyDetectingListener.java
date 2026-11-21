/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.datasource;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

/**
 * A {@link SubscriptionListener} that flags any concurrent delivery for the same key — the plugin's
 * per-key ordering obligation (plugin-spi.md §threading). It briefly holds each key "in flight"
 * (via {@link LockSupport#parkNanos}, not a blocking test sleep) to widen the detection window.
 */
public final class ConcurrencyDetectingListener implements SubscriptionListener {

    private static final long HOLD_NANOS = 50_000L;

    private final Set<RecordKey> inFlight = ConcurrentHashMap.newKeySet();
    private final Object monitor = new Object();
    private volatile boolean concurrentSameKey;
    private int total;

    /** Creates a listener that has seen no deliveries and no concurrent same-key overlap. */
    public ConcurrencyDetectingListener() {
        // Nothing to initialise beyond the field defaults.
    }

    @Override
    public void onRecord(final RecordKey key, final FieldMap fields) {
        deliver(key);
    }

    @Override
    public void onPatch(final RecordKey key, final FieldMap changed) {
        deliver(key);
    }

    @Override
    public void onDelete(final RecordKey key) {
        deliver(key);
    }

    @Override
    public void onClear() {
        // No key to track.
    }

    private void deliver(final RecordKey key) {
        if (!inFlight.add(key)) {
            concurrentSameKey = true;
        }
        LockSupport.parkNanos(HOLD_NANOS);
        inFlight.remove(key);
        synchronized (monitor) {
            total++;
            monitor.notifyAll();
        }
    }

    /**
     * Whether two deliveries for the same key ever overlapped.
     *
     * @return {@code true} once any {@code onRecord}/{@code onPatch}/{@code onDelete} arrived while another
     *         delivery for an equal {@link RecordKey} was still in flight; it never resets
     */
    public boolean sawConcurrentSameKey() {
        return concurrentSameKey;
    }

    /**
     * Blocks until at least {@code min} record/patch/delete callbacks have completed, or the timeout lapses.
     * {@code onClear} is not counted.
     *
     * @param min           the number of completed deliveries to wait for; zero or less returns at once
     * @param timeoutMillis the longest to wait, in milliseconds
     * @return {@code true} if the count reached {@code min}, {@code false} if the timeout lapsed first
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public boolean awaitTotal(final int min, final long timeoutMillis) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        synchronized (monitor) {
            while (total < min) {
                final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
                if (remaining <= 0) {
                    return false;
                }
                monitor.wait(remaining);
            }
            return true;
        }
    }
}
