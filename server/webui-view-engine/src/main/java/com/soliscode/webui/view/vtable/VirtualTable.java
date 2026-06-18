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
 */
public final class VirtualTable implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(VirtualTable.class.getName());

    /** Subscribes to a source table's delta stream, delivering each delta to {@code onDelta}. */
    @FunctionalInterface
    public interface SourceSubscriber {
        AutoCloseable subscribe(String tableId, Consumer<RecordDelta> onDelta);
    }

    private final String id;
    private final List<AutoCloseable> subscriptions;

    private VirtualTable(final String tableId, final List<AutoCloseable> sourceSubscriptions) {
        this.id = tableId;
        this.subscriptions = sourceSubscriptions;
    }

    /**
     * Build the pipeline for {@code spec} (against {@code tableSchemas}), subscribe its input tables via
     * {@code subscriber}, and emit its deltas to {@code output}.
     */
    public static VirtualTable instantiate(final VirtualTableSpec spec,
            final Map<String, Map<String, FieldType>> tableSchemas, final SourceSubscriber subscriber,
            final OperatorSink output) {
        Objects.requireNonNull(subscriber, "subscriber");
        final OperatorPipeline pipeline = VirtualTablePipelineFactory.build(spec, tableSchemas, output);
        final List<AutoCloseable> subscriptions = new ArrayList<>();
        try {
            for (final String table : pipeline.inputTables()) {
                subscriptions.add(subscriber.subscribe(table, delta -> pipeline.apply(table, delta)));
            }
        } catch (final RuntimeException e) {
            closeAll(subscriptions);   // roll back any partial subscriptions
            throw e;
        }
        return new VirtualTable(spec.id(), subscriptions);
    }

    public String id() {
        return id;
    }

    @Override
    public void close() {
        closeAll(subscriptions);
        subscriptions.clear();
    }

    private static void closeAll(final List<AutoCloseable> subscriptions) {
        for (final AutoCloseable subscription : subscriptions) {
            try {
                subscription.close();
            } catch (final Exception e) {
                LOG.log(Level.WARNING, () -> "failed to close a virtual-table source subscription", e);
            }
        }
    }
}
