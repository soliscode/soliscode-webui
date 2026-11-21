/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ScopeText#forLog}: every code point that can split, erase or reorder a log line becomes a
 * space, at each edge of each range it filters, and its neighbours outside those ranges pass through.
 */
class ScopeTextTest {

    private static String logged(final int cp) {
        final String value = "a" + Character.toString(cp) + "b";
        return ScopeText.forLog(new TableScope("t", FieldMap.builder().string("p", value).build()));
    }

    @Test
    void eachFilteredCodePointBecomesASpace() {
        final int[] unsafe = {
            0x00, '\n', '\r', '\t', 0x1B, 0x7F, 0x85, 0x9F,   // ISO controls: C0, DEL, C1
            0x2028, 0x2029,                                   // LS, PS
            0x202A, 0x202C, 0x202E,                           // bidi embedding/override, both edges
            0x2066, 0x2068, 0x2069,                           // bidi isolates, both edges
        };
        for (final int cp : unsafe) {
            assertEquals("t FieldMap{p=a b}", logged(cp), () -> "U+" + Integer.toHexString(cp));
        }
    }

    @Test
    void theNeighboursOfEachRangePassThrough() {
        final int[] safe = {' ', 0xA0, 0x2027, 0x202F, 0x2065, 0x206A, 0x1F600};
        for (final int cp : safe) {
            assertEquals("t FieldMap{p=a" + Character.toString(cp) + "b}", logged(cp),
                    () -> "U+" + Integer.toHexString(cp));
        }
    }
}
