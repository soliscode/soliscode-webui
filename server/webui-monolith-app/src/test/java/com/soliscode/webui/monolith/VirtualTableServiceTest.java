package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.protocol.v1.ColumnSchema;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.view.vtable.VirtualTableRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Wires the active metadata's physical-input virtual tables over the real (in-proc) transport (#45): the
 * pipeline consumes its source table off the bus and its output is served as a local TableHandle.
 */
class VirtualTableServiceTest {

    // A source `prices` and a virtual table that filters then derives from it — inputs are physical (bus)
    // tables only. The derive exercises float64/bool/decimal output carriers being served in the schema.
    private static final String WITH_VTABLE = """
        { "tables": [
          { "id": "prices", "type": "source", "source": "s", "key": ["symbol"],
            "columns": [ {"id":"symbol","type":"string"}, {"id":"bidSize","type":"int64"} ] },
          { "id": "active", "type": "virtual", "key": ["symbol"],
            "pipeline": [
              { "op": "filter", "input": "prices", "expr": "bidSize != 0" },
              { "op": "derive", "columns": [
                  {"id":"half","type":"float64","expr":"double(bidSize) / 2.0"},
                  {"id":"big","type":"bool","expr":"bidSize > 3"},
                  {"id":"scaled","type":"decimal","expr":"double(bidSize) * 1.5"} ] } ] }
        ] }""";

    private static final String WITHOUT_VTABLE = """
        { "tables": [
          { "id": "prices", "type": "source", "source": "s", "key": ["symbol"],
            "columns": [ {"id":"symbol","type":"string"}, {"id":"bidSize","type":"int64"} ] }
        ] }""";

    private static AppDefinition def(final String version, final String json) {
        return new AppDefinition("app", version, "etag-" + version, json);
    }

    @Test
    void instantiatesAndServesAPhysicalInputVirtualTableFedFromTheBus() {
        final InProcTransport transport = new InProcTransport();
        final Map<String, MarketDataBackend.TableHandle> tables = new ConcurrentHashMap<>();
        final VirtualTableService service =
                new VirtualTableService(transport, new VirtualTableRegistry(), tables);

        service.onActivated(def("1.0", WITH_VTABLE));

        final MarketDataBackend.TableHandle handle = tables.get("active");
        assertNotNull(handle, "the virtual table is served as a TableHandle");
        assertEquals(List.of("symbol", "bidSize", "half", "big", "scaled"),
                handle.schema().stream().map(ColumnSchema::getId).toList(),
                "the derived output schema (all carriers) is served");

        // Feed the source bus: the pipeline consumes it live and writes to the served local table.
        final RecordPublisher publisher = transport.recordPublisher("prices");
        publisher.publish(new RecordDelta.Upsert(RecordKey.of("AAA"),
                FieldMap.builder().string("symbol", "AAA").int64("bidSize", 0).build()), 0L); // filtered out
        publisher.publish(new RecordDelta.Upsert(RecordKey.of("BBB"),
                FieldMap.builder().string("symbol", "BBB").int64("bidSize", 5).build()), 0L); // kept

        assertEquals(1, handle.table().size(), "only the bidSize != 0 row passes the filter into the vtable");
    }

    @Test
    void tearsDownAVirtualTableNoLongerDefinedOnReactivation() {
        final InProcTransport transport = new InProcTransport();
        final Map<String, MarketDataBackend.TableHandle> tables = new ConcurrentHashMap<>();
        final VirtualTableService service =
                new VirtualTableService(transport, new VirtualTableRegistry(), tables);

        service.onActivated(def("1.0", WITH_VTABLE));
        assertNotNull(tables.get("active"));

        service.onActivated(def("2.0", WITHOUT_VTABLE)); // the vtable is gone
        assertFalse(tables.containsKey("active"), "a virtual table no longer defined is torn down + unserved");
    }
}
