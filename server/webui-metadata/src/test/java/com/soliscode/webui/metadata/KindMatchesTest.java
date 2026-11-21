/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ParamValues#kindMatches}: which JSON kinds can write a literal of each declared type. The cells
 * the scope vectors leave untaken: a missing literal, a float64 (finite numbers only), and a bool.
 */
final class KindMatchesTest {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    @Test
    void aNullLiteralMatchesNoType() {
        for (final String type : ParamValues.knownTypes()) {
            assertFalse(ParamValues.kindMatches(type, null), type);
        }
    }

    @Test
    void aFloat64IsAnyFiniteNumber() {
        assertTrue(ParamValues.kindMatches("float64", JSON.numberNode(1.5)));
        assertTrue(ParamValues.kindMatches("float64", JSON.numberNode(2)));
        assertFalse(ParamValues.kindMatches("float64", JSON.numberNode(Double.POSITIVE_INFINITY)));
        assertFalse(ParamValues.kindMatches("float64", JSON.textNode("1.5")));
    }

    @Test
    void aBoolIsABooleanOnly() {
        assertTrue(ParamValues.kindMatches("bool", JSON.booleanNode(false)));
        assertFalse(ParamValues.kindMatches("bool", JSON.textNode("true")));
    }
}
