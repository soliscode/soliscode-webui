/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The simulator's oracle agrees with the finance panels' draw rule on every case of the shared vector
 * the TypeScript {@code book-state.test.ts} runs (#295).
 */
class BookStateOracleVectorTest {

    private static final Path VECTOR =
            Path.of("..", "..", "metadata", "vectors", "packs", "finance-book-state.json");

    private static long total(final JsonNode c) {
        final JsonNode total = c.get("total");
        assertTrue(total.isIntegralNumber() && total.canConvertToLong(), "total is an integer in: " + c.get("name"));
        return total.longValue();
    }

    @Test
    void theOracleAgreesWithEveryCase() throws IOException {
        final JsonNode cases = new ObjectMapper().readTree(Files.readString(VECTOR)).get("cases");
        final Set<String> verdicts = new HashSet<>();
        for (final JsonNode c : cases) {
            final List<FieldMap> rows = new ArrayList<>();
            for (final JsonNode r : c.get("rows")) {
                final FieldMap.Builder row = FieldMap.builder();
                // Strict, never coerced (asText/asLong would silently turn a future decimal or a
                // mis-typed value into something else): a value of another type fails the case.
                if (r.has("symbol")) {
                    assertTrue(r.get("symbol").isTextual(), "symbol is a string in: " + c.get("name"));
                    row.string(OrderBookMarket.COL_SYMBOL, r.get("symbol").textValue());
                }
                for (final String size : List.of(OrderBookMarket.COL_BID_SIZE, OrderBookMarket.COL_ASK_SIZE)) {
                    if (r.has(size)) {
                        assertTrue(r.get(size).isIntegralNumber() && r.get(size).canConvertToLong(),
                                size + " is an int64 in: " + c.get("name"));
                        row.int64(size, r.get(size).longValue());
                    }
                }
                rows.add(row.build());
            }
            final String expected = c.get("expect").asText();
            verdicts.add(expected);
            assertEquals(expected, BookStateOracle.verdict(rows, total(c)), c.get("name").asText());
        }
        assertEquals(Set.of(BookStateOracle.EMPTY, BookStateOracle.SELECT, BookStateOracle.BOOK), verdicts,
                "the vector covers every verdict");
    }
}
