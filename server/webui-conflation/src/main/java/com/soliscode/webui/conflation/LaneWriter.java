package com.soliscode.webui.conflation;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A per-connection bounded, strict-priority multi-lane queue (ADR-0014). Each {@link Lane} has its
 * own bounded FIFO; {@link #poll()} always drains the highest-priority non-empty lane, so a
 * {@code COMMAND_ACK} is delivered ahead of a backed-up {@code DATA} lane (D1). Every lane is
 * bounded (D3): {@link #offer} returns {@code false} when a lane is full rather than growing
 * without limit — the caller (conflation scheduler) degrades by cadence instead.
 *
 * <p>Thread-safe: the conflation/snapshot producers {@code offer} and the writer thread
 * {@code poll} concurrently.
 *
 * @param <T> queued frame type
 */
public final class LaneWriter<T> {

    /** Default per-lane capacities; DATA is largest but still bounded (gateway contract). */
    private static final Map<Lane, Integer> DEFAULT_CAPACITIES = Map.of(
            Lane.COMMAND_ACK, 256,
            Lane.CONTROL, 256,
            Lane.SNAPSHOT, 512,
            Lane.DATA, 1024);

    private final Object lock = new Object();
    private final EnumMap<Lane, Deque<T>> queues = new EnumMap<>(Lane.class);
    private final EnumMap<Lane, Integer> capacities = new EnumMap<>(Lane.class);

    public LaneWriter() {
        this(DEFAULT_CAPACITIES);
    }

    public LaneWriter(final Map<Lane, Integer> laneCapacities) {
        Objects.requireNonNull(laneCapacities, "laneCapacities");
        for (final Lane lane : Lane.values()) {
            queues.put(lane, new ArrayDeque<>());
            capacities.put(lane, Objects.requireNonNull(
                    laneCapacities.getOrDefault(lane, DEFAULT_CAPACITIES.get(lane)), "capacity for " + lane));
        }
    }

    /** Enqueues {@code frame} on {@code lane}; returns false (no enqueue) if that lane is full. */
    public boolean offer(final Lane lane, final T frame) {
        Objects.requireNonNull(lane, "lane");
        Objects.requireNonNull(frame, "frame");
        synchronized (lock) {
            final Deque<T> queue = queue(lane);
            if (queue.size() >= capacity(lane)) {
                return false;
            }
            queue.addLast(frame);
            return true;
        }
    }

    /** Removes and returns the head of the highest-priority non-empty lane, or null if all empty. */
    public @Nullable T poll() {
        synchronized (lock) {
            for (final Lane lane : Lane.values()) {
                final Deque<T> queue = queue(lane);
                if (!queue.isEmpty()) {
                    return queue.pollFirst();
                }
            }
            return null;
        }
    }

    public int size(final Lane lane) {
        Objects.requireNonNull(lane, "lane");
        synchronized (lock) {
            return queue(lane).size();
        }
    }

    public boolean isFull(final Lane lane) {
        Objects.requireNonNull(lane, "lane");
        synchronized (lock) {
            return queue(lane).size() >= capacity(lane);
        }
    }

    public boolean isEmpty() {
        synchronized (lock) {
            for (final Lane lane : Lane.values()) {
                if (!queue(lane).isEmpty()) {
                    return false;
                }
            }
            return true;
        }
    }

    // The constructor fills both maps for every Lane with non-null values (it refuses a null capacity),
    // and every public method refuses a null lane, so these lookups always find an entry.

    private Deque<T> queue(final Lane lane) {
        return Objects.requireNonNull(queues.get(lane), "every lane has a queue");
    }

    private int capacity(final Lane lane) {
        return Objects.requireNonNull(capacities.get(lane), "every lane has a capacity");
    }
}
