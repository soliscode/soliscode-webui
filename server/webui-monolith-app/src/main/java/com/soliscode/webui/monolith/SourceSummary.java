/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/**
 * Which addresses an auth-failure window's failures came from, in bounded memory (ADR-0053 D6).
 *
 * <p>A Space-Saving summary of {@link #CAPACITY} counters. A new address takes a free counter, or, once
 * every counter is taken, the minimum counter's, inheriting its count plus one; the inherited count is
 * kept as that entry's {@code error}. Any address with more than 1/CAPACITY of the window's failures is
 * then guaranteed to hold a counter, so filling the table from many cheap addresses cannot hide the one
 * sending most of the failures, as first-come tracking would. Counts are exact until the first eviction
 * ({@code saturated}); after it, {@code count - error} is an entry's guaranteed floor.
 *
 * <p>Not thread-safe: {@link AuthFailureLedger} updates and drains it under one lock.
 */
final class SourceSummary {

    /** Counters per window: the memory bound, and the 1/CAPACITY share a heavy hitter must exceed. */
    static final int CAPACITY = 1024;
    /** How many addresses a window's row names. */
    static final int TOP = 5;

    /** Largest count first; ties by address, so a row (and a test) is deterministic. */
    private static final Comparator<Entry> ORDER =
            Comparator.comparingLong(Entry::count).reversed().thenComparing(Entry::address);

    private final int capacity;
    /** Address → {count, error}. */
    private final Map<String, long[]> counters = new HashMap<>();
    private boolean saturated;

    SourceSummary() {
        this(CAPACITY);
    }

    /** With a smaller capacity, for the test that fills it. */
    SourceSummary(final int counterCapacity) {
        this.capacity = counterCapacity;
    }

    /** One failure from {@code address}. O(1), or O(capacity) when it evicts. */
    void add(final String address) {
        final long[] counter = counters.get(address);
        if (counter != null) {
            counter[0]++;
            return;
        }
        if (counters.size() < capacity) {
            counters.put(address, new long[] {1, 0});
            return;
        }
        saturated = true;
        @Nullable String victim = null;
        long min = Long.MAX_VALUE;
        for (final Map.Entry<String, long[]> held : counters.entrySet()) {
            if (held.getValue()[0] < min) {
                min = held.getValue()[0];
                victim = held.getKey();
            }
        }
        counters.remove(victim);
        counters.put(address, new long[] {min + 1, min});
    }

    boolean isEmpty() {
        return counters.isEmpty();
    }

    /** This window's summary, and an empty one for the next. */
    Snapshot drain() {
        final List<Entry> all = new ArrayList<>(counters.size());
        counters.forEach((address, c) -> all.add(new Entry(address, c[0], c[1])));
        all.sort(ORDER);
        final Snapshot snapshot = new Snapshot(counters.size(), saturated, List.copyOf(all.subList(0,
                Math.min(TOP, all.size()))));
        counters.clear();
        saturated = false;
        return snapshot;
    }

    /**
     * A drained window.
     *
     * @param distinct  distinct addresses seen; the capacity once saturated
     * @param saturated whether a counter was evicted, so counts are upper bounds
     * @param top       the {@link #TOP} largest counts, largest first
     */
    record Snapshot(int distinct, boolean saturated, List<Entry> top) {
    }

    /**
     * One address's failures.
     *
     * @param address the normalised source address ({@code ""} and {@code "invalid"} count like any other)
     * @param count   its failures; an upper bound once saturated
     * @param error   the count it inherited on eviction; 0 while exact
     */
    record Entry(String address, long count, long error) {
    }
}
