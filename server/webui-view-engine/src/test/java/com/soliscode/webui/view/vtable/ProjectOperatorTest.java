package com.soliscode.webui.view.vtable;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static com.soliscode.webui.view.vtable.OperatorTestSupport.materialize;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materializeOutput;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Project operator: narrows rows to selected columns, keeps every row, and passes deletes through. */
class ProjectOperatorTest {

    @Test
    void narrowsRowsToTheSelectedColumns() {
        final Map<RecordKey, FieldMap> out = materializeOutput(new ProjectOperator(List.of("a", "c")),
                List.of(new RecordDelta.Upsert(RecordKey.of("k"),
                        FieldMap.builder().int64("a", 1).int64("b", 2).int64("c", 3).build())));
        assertEquals(Map.of(RecordKey.of("k"), FieldMap.builder().int64("a", 1).int64("c", 3).build()), out);
    }

    @Test
    void omitsSelectedColumnsAbsentFromTheRow() {
        final Map<RecordKey, FieldMap> out = materializeOutput(new ProjectOperator(List.of("a", "missing")),
                List.of(new RecordDelta.Upsert(RecordKey.of("k"), FieldMap.builder().int64("a", 1).build())));
        assertEquals(Map.of(RecordKey.of("k"), FieldMap.builder().int64("a", 1).build()), out);
    }

    @Test
    void passesDeletesThrough() {
        final Map<RecordKey, FieldMap> out = materializeOutput(new ProjectOperator(List.of("a")),
                List.of(new RecordDelta.Upsert(RecordKey.of("k"), FieldMap.builder().int64("a", 1).build()),
                        new RecordDelta.Delete(RecordKey.of("k"))));
        assertEquals(Map.of(), out);
    }

    @Test
    void rejectsAnEmptyColumnList() {
        assertThrows(IllegalArgumentException.class, () -> new ProjectOperator(List.of()));
    }

    @Property
    void keepsEveryRowAndOnlyTheSelectedColumns(@ForAll("rowStreams") final List<RecordDelta> inputs) {
        final List<String> selected = List.of("a", "b");
        final Map<RecordKey, FieldMap> output = materializeOutput(new ProjectOperator(selected), inputs);
        final Map<RecordKey, FieldMap> input = materialize(inputs);

        assertEquals(input.keySet(), output.keySet(), "project keeps every row");
        for (final Map.Entry<RecordKey, FieldMap> row : input.entrySet()) {
            final Set<String> expectedColumns = new LinkedHashSet<>(selected);
            expectedColumns.retainAll(row.getValue().columns());
            assertEquals(expectedColumns, output.get(row.getKey()).columns(),
                    "output carries exactly the selected columns present in the input row");
        }
    }

    @Provide
    Arbitrary<List<RecordDelta>> rowStreams() {
        final Arbitrary<String> keys = Arbitraries.of("k0", "k1", "k2");
        final Arbitrary<RecordDelta> upserts = Combinators.combine(keys,
                Arbitraries.longs().between(0, 5), Arbitraries.longs().between(0, 5),
                Arbitraries.longs().between(0, 5)).as(ProjectOperatorTest::row);
        final Arbitrary<RecordDelta> deletes = keys.map(OperatorTestSupport::delete);
        return Arbitraries.oneOf(upserts, upserts, deletes).list().ofMaxSize(30);
    }

    /** A row carrying columns a, b, c (so projecting [a, b] drops c). */
    private static RecordDelta row(final String key, final long a, final long b, final long c) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().int64("a", a).int64("b", b).int64("c", c).build());
    }
}
