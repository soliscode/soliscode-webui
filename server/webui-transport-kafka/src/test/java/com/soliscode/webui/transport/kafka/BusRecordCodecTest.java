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
import com.soliscode.webui.protocol.v1.FieldValue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /**
     * A decimal too long to read is refused WITHOUT paying the parse.
     *
     * <p>Asserted by elapsed TIME, because the cost is the defect: a test that only checked the
     * refusal would pass just as well with the bound removed. Measured on this JDK, {@code new
     * BigDecimal(...)} on a million digits takes ~24 seconds, and this runs on the records consumer
     * thread — which is deliberately not per-record contained (#196), so the cost is the whole
     * table's data plane. The call site's guard catches a malformed value's throw; it cannot catch
     * the seconds, which is why the bound has to precede the parse rather than wrap it.
     */
    @Test
    void aDecimalTooLongToReadIsRefusedWithoutParsingIt() {
        final String million = "9".repeat(1_000_000);
        final BusRecord record = BusRecord.newBuilder()
                .setKind(BusRecord.Kind.KIND_UPSERT)
                .setKey("k")
                .putFields("price", FieldValue.newBuilder().setDecimalValue(million).build())
                .build();

        final long start = System.nanoTime();
        assertThrows(IllegalArgumentException.class,
                () -> BusRecordCodec.decode(record.toByteArray()),
                "an unreadable decimal must be refused as malformed");
        final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

        assertTrue(elapsedMillis < 5_000L,
                "refusing must not cost the parse it exists to avoid, but took " + elapsedMillis + "ms");
    }

    /** ...and an ordinary decimal still decodes, at whatever scale its source produced. */
    @Test
    void anOrdinaryDecimalKeepsItsSourceScale() {
        final BusRecord record = BusRecord.newBuilder()
                .setKind(BusRecord.Kind.KIND_UPSERT)
                .setKey("k")
                .putFields("price", FieldValue.newBuilder().setDecimalValue("1.50").build())
                .build();

        final RecordDelta delta = BusRecordCodec.decode(record.toByteArray());
        final Upsert upsert = (Upsert) delta;
        assertEquals(new java.math.BigDecimal("1.50"), upsert.fields().get("price"),
                "a ROW keeps the scale its source produced — only a scope value is canonical");
    }
}
