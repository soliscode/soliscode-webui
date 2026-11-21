/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two JavaScript semantics {@link SettingValues} reimplements, cell by cell: {@code ===} over JSON
 * primitives, and the WhiteSpace/LineTerminator set {@code String.prototype.trim} strips before
 * {@code Number()} reads a string.
 */
final class SettingValuesTest {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    @Test
    void strictEqualsComparesPrimitivesOfOneKindOnly() {
        final JsonNode yes = JSON.booleanNode(true);
        assertTrue(SettingValues.strictEquals(yes, JSON.booleanNode(true)));
        assertFalse(SettingValues.strictEquals(yes, JSON.booleanNode(false)));
        assertTrue(SettingValues.strictEquals(JSON.nullNode(), JSON.nullNode()));
        // Across kinds nothing is equal, as `===` has it: "1" !== 1, true !== "true", null !== "null".
        assertFalse(SettingValues.strictEquals(JSON.textNode("1"), JSON.numberNode(1)));
        assertFalse(SettingValues.strictEquals(yes, JSON.textNode("true")));
        assertFalse(SettingValues.strictEquals(JSON.nullNode(), JSON.textNode("null")));
        assertFalse(SettingValues.strictEquals(JSON.textNode("null"), JSON.nullNode()));
    }

    @Test
    void numberTrimsEveryJavaScriptWhitespaceAndLineTerminator() {
        // TAB, VT, FF, ZWNBSP, LF, CR, LS, PS, and a Zs (NBSP), each on both ends.
        for (final char c : new char[] {0x09, 0x0B, 0x0C, 0xFEFF, 0x0A, 0x0D, 0x2028, 0x2029, 0x00A0}) {
            assertEquals(7.0, SettingValues.jsNumber(c + "7" + c), () -> "U+" + Integer.toHexString(c));
        }
    }

    @Test
    void aZeroWidthSpaceIsNotJavaScriptWhitespace() {
        // U+200B is a format character (Cf), not Zs: `Number("​7")` is NaN.
        assertTrue(Double.isNaN(SettingValues.jsNumber((char) 0x200B + "7")));
    }
}
