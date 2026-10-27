package com.soliscode.webui.datasource.simulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The simulator's oracle agrees with the finance panels' draw rule on every case of the shared vector
 * the TypeScript {@code book-state.test.ts} runs (#295).
 */
class BookStateOracleVectorTest {

    private static final Path VECTOR =
            Path.of("..", "..", "metadata", "vectors", "packs", "finance-book-state.json");

    @Test
    void theOracleAgreesWithEveryCase() throws IOException {
        final JsonNode cases = new ObjectMapper().readTree(Files.readString(VECTOR)).get("cases");
        final Set<String> verdicts = new HashSet<>();
        for (final JsonNode c : cases) {
            final List<FieldMap> rows = new ArrayList<>();
            for (final JsonNode r : c.get("rows")) {
                final FieldMap.Builder row = FieldMap.builder();
                if (r.has("symbol")) {
                    row.string(OrderBookMarket.COL_SYMBOL, r.get("symbol").asText());
                }
                if (r.has("bidSize")) {
                    row.int64(OrderBookMarket.COL_BID_SIZE, r.get("bidSize").asLong());
                }
                if (r.has("askSize")) {
                    row.int64(OrderBookMarket.COL_ASK_SIZE, r.get("askSize").asLong());
                }
                rows.add(row.build());
            }
            final String expected = c.get("expect").asText();
            verdicts.add(expected);
            assertEquals(expected, BookStateOracle.verdict(rows, c.get("total").asLong()), c.get("name").asText());
        }
        assertEquals(Set.of(BookStateOracle.EMPTY, BookStateOracle.SELECT, BookStateOracle.BOOK), verdicts,
                "the vector covers every verdict");
    }
}
