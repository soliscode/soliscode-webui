/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

/**
 * Shares one {@link VirtualTable} evaluation per id across all subscribers and reference-counts it (doc
 * 06 §Virtual table model: "one evaluation per UI server regardless of subscriber count;
 * reference-counted by the Subscription Manager and torn down when demand drops, with linger"). The first
 * {@link #acquire} for an id builds the instance; each acquire hands back a {@link Lease}, and when the
 * last lease is released the instance is <em>not</em> torn down immediately — a {@link LingerScheduler}
 * holds it for a linger window so a brief unsubscribe/resubscribe (a panel close+reopen, a resume window,
 * a drain wave) reuses it rather than rebuilding. A re-acquire within the window cancels the teardown.
 *
 * <p>Thread-safe: acquire/release/expiry are synchronized; each lease releases at most once (atomic), and
 * a lease only decrements the exact holder it acquired — so a lease released after its table was torn down
 * (and possibly rebuilt under the same id) never affects the new instance. The scheduled teardown re-checks
 * that the holder is still the live one and still idle, so a re-acquire that races the timer never tears a
 * live table down.
 */
public final class VirtualTableRegistry {

    /** The production linger window (doc 06 / subscription-manager.md default). */
    private static final long DEFAULT_LINGER_MS = 30_000;
    /** One daemon scheduler shared by every default registry — never keeps the JVM alive, never leaks. */
    private static final ScheduledExecutorService DEFAULT_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                final Thread thread = new Thread(runnable, "vtable-linger");
                thread.setDaemon(true);
                return thread;
            });

    private static final class Holder {
        private final String id;
        private final VirtualTable table;
        private int refs;
        private LingerScheduler.@Nullable Handle lingering; // non-null while idle in the linger window
        private long lingerGeneration; // bumped per scheduled teardown, so a stale one can't expire a newer

        private Holder(final String tableId, final VirtualTable virtualTable) {
            this.id = tableId;
            this.table = virtualTable;
        }
    }

    private final Map<String, Holder> live = new HashMap<>();
    private final LingerScheduler lingerScheduler;

    /** A registry with the default 30s linger backed by a shared daemon scheduler. */
    public VirtualTableRegistry() {
        this(defaultLingerScheduler());
    }

    /**
     * A registry whose linger teardown is scheduled by {@code scheduler} (injected for policy/testing).
     *
     * @param scheduler schedules the teardown of a table whose last lease was released
     */
    public VirtualTableRegistry(final LingerScheduler scheduler) {
        this.lingerScheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /**
     * Acquire a shared lease on the virtual table {@code id}, building it via {@code creator} on the first
     * acquire (subsequent acquires share that instance and ignore {@code creator}). Re-acquiring a table
     * that is lingering (idle, awaiting teardown) cancels the teardown and reuses the instance.
     *
     * @param id      the virtual table id
     * @param creator builds the table when none is live for {@code id}; called under the registry's lock
     *                and must not return {@code null}
     * @return a new lease on the shared instance; close it to release
     */
    public synchronized Lease acquire(final String id, final Supplier<VirtualTable> creator) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(creator, "creator");
        final Holder holder = live.computeIfAbsent(id, key -> new Holder(key,
                Objects.requireNonNull(creator.get(), "creator returned null")));
        if (holder.lingering != null) {
            holder.lingering.cancel(); // re-acquired within the linger window — keep the instance
            holder.lingering = null;
        }
        holder.refs++;
        return new Lease(holder);
    }

    /**
     * Whether a virtual table is currently instantiated — including while it is lingering (idle).
     *
     * @param id the virtual table id
     * @return {@code true} from its first acquire until its linger teardown runs
     */
    public synchronized boolean isLive(final String id) {
        return live.containsKey(id);
    }

    private synchronized void release(final Holder holder) {
        // Only the currently-live holder for its id counts (it may have been torn down/rebuilt). On the last
        // reference, linger: schedule teardown rather than closing now, so a prompt re-acquire reuses it.
        if (live.get(holder.id) == holder && --holder.refs == 0) {
            final long generation = ++holder.lingerGeneration;
            holder.lingering = lingerScheduler.scheduleTeardown(() -> expire(holder, generation));
        }
    }

    private synchronized void expire(final Holder holder, final long generation) {
        // Tear down only if this is still the live holder, still idle, AND this is still the CURRENT linger
        // window. The generation guards a stale teardown that had already started running when a re-acquire
        // cancelled it (cancel can't stop a running task): a later release opens a fresh window (a new
        // generation), which this stale expiry must not collapse. refs alone isn't enough — a re-acquire +
        // release leaves refs at 0 again.
        if (live.get(holder.id) == holder && holder.refs == 0 && holder.lingerGeneration == generation) {
            live.remove(holder.id);
            holder.table.close();
        }
    }

    private static LingerScheduler defaultLingerScheduler() {
        return teardown -> {
            final ScheduledFuture<?> future =
                    DEFAULT_EXECUTOR.schedule(teardown, DEFAULT_LINGER_MS, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        };
    }

    /** A subscriber's reference to a shared virtual table; close to release it (idempotent). */
    public final class Lease implements AutoCloseable {

        private final Holder holder;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(final Holder leaseHolder) {
            this.holder = leaseHolder;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {   // release exactly once, even under concurrent close
                release(holder);
            }
        }
    }
}
