package com.soliscode.webui.plugin.host.ingest;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    /**
     * A row's scope is decided by its param COLUMNS, never by its {@link RecordKey}.
     *
     * <p>The key is an opaque plugin-chosen string — nothing can be parsed out of it — which is exactly
     * why ADR-0035 §3 requires every param to be a column of its table. These keys are deliberately
     * unrelated to the `dir` values so that a filter which cheated by reading the key would fail.
     */
    @Test
    void scopedRowsAreSelectedByParamColumnsNotByKey() {
        cache.apply(new RecordDelta.Upsert(RecordKey.of("k1"),
                FieldMap.builder().put("dir", "/home").put("name", "a").build()));
        cache.apply(new RecordDelta.Upsert(RecordKey.of("k2"),
                FieldMap.builder().put("dir", "/etc").put("name", "b").build()));

        final List<TableRecord> home =
                cache.rows("t", FieldMap.builder().put("dir", "/home").build());
        assertEquals(1, home.size());
        assertEquals("a", home.get(0).fields().getString("name"));
        assertEquals(2, cache.rows("t").size(), "an unscoped read is still the whole table");
    }

    /** Releasing a scope drops exactly its rows, and says how many. */
    @Test
    void evictingAScopeDropsOnlyThatScopesRows() {
        cache.apply(new RecordDelta.Upsert(RecordKey.of("k1"),
                FieldMap.builder().put("dir", "/home").build()));
        cache.apply(new RecordDelta.Upsert(RecordKey.of("k2"),
                FieldMap.builder().put("dir", "/etc").build()));

        assertEquals(1, cache.evictScope(FieldMap.builder().put("dir", "/etc").build()));
        assertEquals(1, cache.size());
        assertEquals("/home", cache.rows("t").get(0).fields().getString("dir"));
    }

    /**
     * An empty scope is refused rather than obeyed.
     *
     * <p>Empty params match every row, so "release one scope" would quietly mean "clear the table" —
     * a whole table disappearing because a caller passed the wrong thing, with nothing to indicate it.
     */
    @Test
    void evictingAnEmptyScopeIsRefused() {
        cache.apply(new RecordDelta.Upsert(RecordKey.of("k1"),
                FieldMap.builder().put("dir", "/home").build()));

        assertThrows(IllegalArgumentException.class, () -> cache.evictScope(FieldMap.empty()));
        assertEquals(1, cache.size(), "nothing was evicted");
    }
}
