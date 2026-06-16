package com.soliscode.webui.transport.kafka;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.bus.v1.BusRecord;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Round-trips every delta kind + every FieldMap value type through the bus record codec. */
class BusRecordCodecTest {

    private static RecordDelta roundTrip(final RecordDelta delta) {
        return BusRecordCodec.decode(BusRecordCodec.encode(delta));
    }

    @Test
    void upsertRoundTripsEveryFieldType() {
        final FieldMap fields = FieldMap.builder()
                .string("sym", "AAPL")
                .int64("size", 4_200_000_000L)
                .float64("ratio", 3.14159)
                .decimal("price", new BigDecimal("187.4250"))
                .bool("halted", true)
                .put("raw", new byte[] {0, 1, 2, -1, 127})
                .build();
        final Upsert upsert = new Upsert(RecordKey.of("AAPL"), fields);

        final RecordDelta decoded = roundTrip(upsert);
        assertInstanceOf(Upsert.class, decoded);
        assertEquals(upsert, decoded);
    }

    @Test
    void patchRoundTripsAndKeepsItsKindDistinctFromUpsert() {
        final FieldMap changed = FieldMap.builder().decimal("price", new BigDecimal("99.99")).build();
        final Patch patch = new Patch(RecordKey.of("MSFT"), changed);

        final RecordDelta decoded = roundTrip(patch);
        assertInstanceOf(Patch.class, decoded);
        assertEquals(patch, decoded);
        // Same key+fields as an Upsert must NOT decode equal — the kind is preserved.
        assertEquals(false, decoded.equals(new Upsert(RecordKey.of("MSFT"), changed)));
    }

    @Test
    void deleteRoundTrips() {
        final Delete delete = new Delete(RecordKey.of("GOOG"));
        final RecordDelta decoded = roundTrip(delete);
        assertInstanceOf(Delete.class, decoded);
        assertEquals(delete, decoded);
    }

    @Test
    void clearRoundTrips() {
        final RecordDelta decoded = roundTrip(new Clear());
        assertInstanceOf(Clear.class, decoded);
    }

    @Test
    void emptyUpsertFieldsRoundTrip() {
        final Upsert upsert = new Upsert(RecordKey.of("EMPTY"), FieldMap.empty());
        final RecordDelta decoded = roundTrip(upsert);
        assertInstanceOf(Upsert.class, decoded);
        assertEquals(upsert, decoded);
    }

    @Test
    void decodeRejectsMalformedBytes() {
        // A clearly-invalid protobuf wire (a leading tag with a truncated varint).
        assertThrows(IllegalArgumentException.class,
                () -> BusRecordCodec.decode(new byte[] {(byte) 0xFF, (byte) 0xFF}));
    }

    @Test
    void decodeRejectsStructurallyInvalidShapes() {
        // Empty bytes / unspecified kind.
        assertThrows(IllegalArgumentException.class, () -> BusRecordCodec.decode(new byte[0]));
        // DELETE must carry no fields.
        final byte[] deleteWithFields = BusRecord.newBuilder()
                .setKind(BusRecord.Kind.KIND_DELETE)
                .setKey("AAPL")
                .putFields("x", com.soliscode.webui.protocol.v1.FieldValue.newBuilder()
                        .setInt64Value(1).build())
                .build().toByteArray();
        assertThrows(IllegalArgumentException.class, () -> BusRecordCodec.decode(deleteWithFields));
        // CLEAR must carry no key.
        final byte[] clearWithKey = BusRecord.newBuilder()
                .setKind(BusRecord.Kind.KIND_CLEAR).setKey("AAPL").build().toByteArray();
        assertThrows(IllegalArgumentException.class, () -> BusRecordCodec.decode(clearWithKey));
    }
}
