/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;

/**
 * A running virtual table (doc 06 §Virtual table model): an {@link OperatorPipeline} built from a
 * {@link VirtualTableSpec}, subscribed to its input source tables and emitting the virtual table's delta
 * stream to {@code output}. Source deltas drive the pipeline incrementally; closing it drops the source
 * subscriptions.
 *
 * <p>The bus is reached through the {@link SourceSubscriber} seam rather than a direct transport
 * dependency, so the View Engine stays transport-agnostic; the UI-server assembly adapts the real
 * Transport (subscribe a table → forward its deltas) to this seam. One instance is evaluated per UI
 * server and shared across subscribers by the {@link VirtualTableRegistry}.
 *
 * <p>The operator pipeline is not thread-safe and a multi-table source may deliver each table's deltas on
 * its own thread (e.g. a Kafka consumer per table). So every source callback is serialized through one
 * lock before touching the pipeline, and callbacks arriving after {@link #close()} are dropped — the
 * lock is the single point of mutual exclusion (an event loop is a later optimization).
 */
public final class VirtualTable implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(VirtualTable.class.getName());

    /** Subscribes to a source table's delta stream, delivering each delta to {@code onDelta}. */
    @FunctionalInterface
    public interface SourceSubscriber {
        /**
         * Subscribe to one source table.
         *
         * @param tableId the source table to follow
         * @param onDelta receives each of its deltas, possibly on a thread of the source's own
         * @return closes the subscription
         */
        AutoCloseable subscribe(String tableId, Consumer<RecordDelta> onDelta);
    }

    private final String id;
    private final OperatorPipeline pipeline;
    private final Object lock = new Object();
    private final List<AutoCloseable> subscriptions = new ArrayList<>();
    private boolean closed;

    private VirtualTable(final String tableId, final OperatorPipeline operatorPipeline) {
        this.id = tableId;
        this.pipeline = operatorPipeline;
    }

    /**
     * Build the pipeline for {@code spec} (against {@code tableSchemas}), subscribe its input tables via
     * {@code subscriber}, and emit its deltas to {@code output}.
     *
     * @param spec         the virtual table definition
     * @param tableSchemas column→type schema per input table
     * @param subscriber   subscribes each of the pipeline's input tables
     * @param output       receives the virtual table's deltas
     * @return the running table; close it to drop its source subscriptions
     * @throws IllegalArgumentException if the definition fails the pipeline's static checks (see
     *         {@link VirtualTablePipelineFactory#compile})
     * @throws RuntimeException whatever {@code subscriber} throws, rethrown after the subscriptions
     *         already made are closed
     */
    public static VirtualTable instantiate(final VirtualTableSpec spec,
            final Map<String, Map<String, FieldType>> tableSchemas, final SourceSubscriber subscriber,
            final OperatorSink output) {
        Objects.requireNonNull(subscriber, "subscriber");
        final OperatorPipeline pipeline = VirtualTablePipelineFactory.build(spec, tableSchemas, output);
        final VirtualTable table = new VirtualTable(spec.id(), pipeline);
        try {
            for (final String sourceTable : pipeline.inputTables()) {
                table.subscriptions.add(subscriber.subscribe(sourceTable,
                        delta -> table.onSourceDelta(sourceTable, delta)));
            }
        } catch (final RuntimeException e) {
            table.close();   // roll back any partial subscriptions
            throw e;
        }
        return table;
    }

    /**
     * The virtual table's id, from its spec.
     *
     * @return {@link VirtualTableSpec#id()} of the spec it was instantiated from
     */
    public String id() {
        return id;
    }

    /** Serialize source callbacks through the lock; drop any that arrive after close. */
    private void onSourceDelta(final String table, final RecordDelta delta) {
        synchronized (lock) {
            if (!closed) {
                pipeline.apply(table, delta);
            }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;   // gate out any further pipeline applies before tearing down subscriptions
        }
        for (final AutoCloseable subscription : subscriptions) {
            try {
                subscription.close();
            } catch (final Exception e) {
                LOG.log(Level.WARNING, () -> "failed to close a virtual-table source subscription", e);
            }
        }
    }
}
