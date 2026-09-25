package com.soliscode.webui.datasource.spi.tck;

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

    public boolean sawConcurrentSameKey() {
        return concurrentSameKey;
    }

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
