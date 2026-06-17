package com.soliscode.webui.plugin.host.ingest;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LastValueCacheTest {

    private final LastValueCache cache = new LastValueCache();

    private static FieldMap n(final long value) {
        return FieldMap.builder().int64("n", value).build();
    }

    @Test
    void upsertReplacesAndPatchMergesKeepingUntouchedFields() {
        cache.apply(new RecordDelta.Upsert(RecordKey.of("a"),
                FieldMap.builder().int64("n", 1).string("s", "x").build()));
        cache.apply(new RecordDelta.Patch(RecordKey.of("a"), n(9)));

        assertEquals(1, cache.size());
        final TableRecord row = cache.rows("t").get(0);
        assertEquals("t", row.tableId());
        assertEquals("a", row.key().value());
        assertEquals(9L, row.fields().getLong("n"), "patch overwrote n");
        assertEquals("x", row.fields().getString("s"), "patch kept the untouched field");
    }

    @Test
    void patchOnAMissingKeyInsertsTheChangedFields() {
        cache.apply(new RecordDelta.Patch(RecordKey.of("b"), n(5)));
        assertEquals(1, cache.size());
        assertEquals(5L, cache.rows("t").get(0).fields().getLong("n"));
    }

    @Test
    void deleteRemovesTheKey() {
        cache.apply(new RecordDelta.Upsert(RecordKey.of("a"), n(1)));
        cache.apply(new RecordDelta.Delete(RecordKey.of("a")));
        assertEquals(0, cache.size());
    }

    @Test
    void clearEmptiesEverything() {
        cache.apply(new RecordDelta.Upsert(RecordKey.of("a"), n(1)));
        cache.apply(new RecordDelta.Upsert(RecordKey.of("b"), n(2)));
        cache.apply(new RecordDelta.Clear());
        assertEquals(0, cache.size());
        assertTrue(cache.rows("t").isEmpty());
    }
}
