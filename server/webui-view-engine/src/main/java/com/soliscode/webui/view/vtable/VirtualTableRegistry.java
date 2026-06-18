package com.soliscode.webui.view.vtable;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Shares one {@link VirtualTable} evaluation per id across all subscribers and reference-counts it (doc
 * 06 §Virtual table model: "one evaluation per UI server regardless of subscriber count;
 * reference-counted by the Subscription Manager and torn down when demand drops"). The first
 * {@link #acquire} for an id builds the instance; each acquire hands back a {@link Lease}, and the
 * instance is closed when the last lease is released. (Linger-on-zero is a later refinement; today
 * teardown is immediate.)
 *
 * <p>Thread-safe: acquire/release are synchronized.
 */
public final class VirtualTableRegistry {

    private static final class Holder {
        private final VirtualTable table;
        private int refs;

        private Holder(final VirtualTable virtualTable) {
            this.table = virtualTable;
        }
    }

    private final Map<String, Holder> live = new HashMap<>();

    /**
     * Acquire a shared lease on the virtual table {@code id}, building it via {@code creator} on the first
     * acquire (subsequent acquires share that instance and ignore {@code creator}).
     */
    public synchronized Lease acquire(final String id, final Supplier<VirtualTable> creator) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(creator, "creator");
        final Holder holder = live.computeIfAbsent(id, key -> new Holder(
                Objects.requireNonNull(creator.get(), "creator returned null")));
        holder.refs++;
        return new Lease(id);
    }

    /** Whether a virtual table is currently instantiated (has at least one live lease). */
    public synchronized boolean isLive(final String id) {
        return live.containsKey(id);
    }

    private synchronized void release(final String id) {
        final Holder holder = live.get(id);
        if (holder != null && --holder.refs == 0) {
            live.remove(id);
            holder.table.close();
        }
    }

    /** A subscriber's reference to a shared virtual table; close to release it (idempotent). */
    public final class Lease implements AutoCloseable {

        private final String id;
        private boolean released;

        private Lease(final String tableId) {
            this.id = tableId;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                release(id);
            }
        }
    }
}
