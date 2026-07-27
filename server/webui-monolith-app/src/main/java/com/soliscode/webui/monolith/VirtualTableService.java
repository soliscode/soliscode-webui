package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.monolith.MarketDataBackend.TableHandle;
import com.soliscode.webui.protocol.v1.ColumnSchema;
import com.soliscode.webui.protocol.v1.ColumnType;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.vtable.VirtualTable;
import com.soliscode.webui.view.vtable.VirtualTableRegistry;

/**
 * Runs the active metadata's virtual tables in the UI server (issue #45, slice 5). On each activation it
 * compiles the definition's virtual tables ({@link VirtualTableSpecParser}) and, for each, instantiates the
 * shared evaluation via the {@link VirtualTableRegistry}: it adapts the bus {@link Transport} to the
 * pipeline's {@link VirtualTable.SourceSubscriber} (each input's delta stream), sinks the pipeline's output
 * into a <em>local</em> {@link MaterializedTable}, and registers that table as a {@link TableHandle} so
 * {@code SwpEndpoint} serves the virtual table exactly like a source table. The output is deliberately NOT
 * republished onto the shared bus — a virtual table is one evaluation per UI server, so republishing would
 * duplicate its stream across servers.
 *
 * <p>This slice wires <b>physical-input</b> virtual tables (every input is a source table, already demanded
 * by {@link MarketDataBackend}). A virtual table that reads another virtual table needs a local delta fan-out
 * between the two evaluations and the transitive demand closure — a tracked follow-up — so it is skipped here.
 * Reconciliation is diff-based: an activation instantiates newly-present virtual tables and tears down ones
 * no longer defined, leaving unchanged ones running (the registry's linger already absorbs a brief gap).
 */
final class VirtualTableService implements MetadataChangeListener {

    private static final Logger log = LoggerFactory.getLogger(VirtualTableService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Transport transport;
    private final VirtualTableRegistry registry;
    private final Map<String, TableHandle> tables;
    private final Map<String, VirtualTableRegistry.Lease> instantiated = new HashMap<>();

    VirtualTableService(final Transport busTransport, final VirtualTableRegistry virtualTableRegistry,
            final Map<String, TableHandle> servedTables) {
        this.transport = busTransport;
        this.registry = virtualTableRegistry;
        this.tables = servedTables;
    }

    @Override
    public synchronized void onActivated(final AppDefinition definition) {
        final VirtualTableCatalog catalog;
        try {
            catalog = VirtualTableSpecParser.parse(MAPPER.readTree(definition.json()));
        } catch (final JsonProcessingException | RuntimeException e) {
            // The definition already passed the publish-time gate; leave running virtual tables as-is rather
            // than tearing them down over an unexpected parse failure.
            log.warn("could not compile virtual tables for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
            return;
        }

        // The physical-input virtual tables this activation wants running (a virtual-on-virtual table needs
        // the local fan-out + demand-closure follow-up, so it is not wired here).
        final Map<String, VirtualTableCatalog.Compiled> desired = new LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> {
            if (compiled.physicalSourceClosure().equals(compiled.immediateInputs())) {
                desired.put(id, compiled);
            } else {
                log.info("virtual table {} reads another virtual table — not yet wired (physical-input only)",
                        id);
            }
        });

        // Tear down any running virtual table no longer defined (or now unsupported).
        for (final Iterator<Map.Entry<String, VirtualTableRegistry.Lease>> it =
                instantiated.entrySet().iterator(); it.hasNext();) {
            final Map.Entry<String, VirtualTableRegistry.Lease> entry = it.next();
            if (!desired.containsKey(entry.getKey())) {
                entry.getValue().close();
                tables.remove(entry.getKey());
                it.remove();
            }
        }
        // Instantiate any newly-defined virtual table (already-running ones keep their instance + table).
        desired.forEach((id, compiled) -> {
            if (!instantiated.containsKey(id)) {
                instantiate(id, compiled, catalog);
            }
        });
    }

    private void instantiate(final String id, final VirtualTableCatalog.Compiled compiled,
            final VirtualTableCatalog catalog) {
        final MaterializedTable output = new MaterializedTable(id);
        final Map<String, Map<String, FieldType>> inputSchemas = new LinkedHashMap<>();
        for (final String input : compiled.immediateInputs()) {
            inputSchemas.put(input, catalog.sourceSchemas().get(input));
        }
        final VirtualTable.SourceSubscriber subscriber = (tableId, onDelta) ->
                transport.subscribeRecords(tableId, forwarding(onDelta));
        final VirtualTableRegistry.Lease lease = registry.acquire(id,
                () -> VirtualTable.instantiate(compiled.spec(), inputSchemas, subscriber, output::apply));
        instantiated.put(id, lease);
        tables.put(id, new TableHandle(output, columns(compiled.outputSchema())));
        log.info("virtual table instantiated + served: {} over {}", id, compiled.immediateInputs());
    }

    /** A bus record handler that forwards deltas (and a clear) into the pipeline's per-input consumer. */
    private static RecordHandler forwarding(final Consumer<RecordDelta> onDelta) {
        return new RecordHandler() {
            @Override
            public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                    final RecordDelta delta) {
                onDelta.accept(delta);
            }

            @Override
            public void onClear() {
                onDelta.accept(new RecordDelta.Clear());
            }

            @Override
            public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
                // A gap on an input surfaces as a re-snapshot upstream; the pipeline recomputes from deltas.
            }

            @Override
            public void onStatus(final TableStatus status) {
                // Input source health is observed on the source table's own subscription, not here.
            }
        };
    }

    private static List<ColumnSchema> columns(final Map<String, FieldType> schema) {
        final List<ColumnSchema> cols = new ArrayList<>();
        schema.forEach((id, type) ->
                cols.add(ColumnSchema.newBuilder().setId(id).setType(columnType(type)).build()));
        return cols;
    }

    private static ColumnType columnType(final FieldType type) {
        return switch (type) {
            case STRING -> ColumnType.COLUMN_TYPE_STRING;
            case INT64 -> ColumnType.COLUMN_TYPE_INT64;
            case FLOAT64 -> ColumnType.COLUMN_TYPE_FLOAT64;
            case DECIMAL -> ColumnType.COLUMN_TYPE_DECIMAL;
            case BOOL -> ColumnType.COLUMN_TYPE_BOOL;
            case TIMESTAMP -> ColumnType.COLUMN_TYPE_TIMESTAMP;
            case ENUM -> ColumnType.COLUMN_TYPE_ENUM;
            default -> ColumnType.COLUMN_TYPE_UNSPECIFIED;
        };
    }
}
