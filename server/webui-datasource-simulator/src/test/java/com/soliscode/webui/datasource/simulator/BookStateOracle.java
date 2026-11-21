/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.util.Collection;

import com.soliscode.webui.common.field.FieldMap;

/**
 * The Java copy of the finance book panels' draw rule ({@code client/packs/finance/src/book-state.ts}),
 * used by {@link MarketFeedTest} to prove which states the simulator can show a client. Both copies run
 * {@code metadata/vectors/packs/finance-book-state.json} ({@link BookStateOracleVectorTest}), so a
 * change to a clause the vector pins fails one side or the other (#295).
 */
final class BookStateOracle {

    static final String EMPTY = "empty";
    static final String SELECT = "select";
    static final String BOOK = "book";

    private BookStateOracle() {
    }

    /** The verdict for a window's rows and the subscription's total. */
    static String verdict(final Collection<FieldMap> rows, final long total) {
        if (total == 0) {
            return EMPTY;
        }
        if (rows.isEmpty() || total != rows.size()) {
            return SELECT;
        }
        String symbol = null;
        boolean bid = false;
        boolean ask = false;
        for (final FieldMap row : rows) {
            final String s = row.getString(OrderBookMarket.COL_SYMBOL);
            if (s == null || symbol != null && !symbol.equals(s)) {
                return SELECT;
            }
            symbol = s;
            bid |= size(row, OrderBookMarket.COL_BID_SIZE) > 0;
            ask |= size(row, OrderBookMarket.COL_ASK_SIZE) > 0;
        }
        return bid && ask ? BOOK : SELECT;
    }

    /** A missing size is no level, as the panel's {@code hasSize} says (int64 sizes: above zero by {@code >}). */
    private static long size(final FieldMap row, final String column) {
        final Long value = row.getLong(column);
        return value == null ? 0 : value;
    }
}
