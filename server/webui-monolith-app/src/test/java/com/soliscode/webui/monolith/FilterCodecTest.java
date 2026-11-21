/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.view.FilterCompileException;
import com.soliscode.webui.view.FilterSpec;
import com.soliscode.webui.view.FilterSpec.Clause;
import com.soliscode.webui.view.FilterSpec.Op;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FilterCodecTest {

    private static void rejects(final String json) {
        assertThrows(FilterCompileException.class, () -> FilterCodec.parse(json));
    }

    @Test
    void blankOrNullIsTheEmptyFilter() {
        assertTrue(FilterCodec.parse("").clauses().isEmpty());
        assertTrue(FilterCodec.parse("   ").clauses().isEmpty());
        assertTrue(FilterCodec.parse(null).clauses().isEmpty());
    }

    @Test
    void parsesClausesWithOperatorsAndValues() {
        final FilterSpec spec = FilterCodec.parse(
                "{\"v\":1,\"all\":[{\"col\":\"price\",\"op\":\"gte\",\"values\":[\"100\"]},"
                        + "{\"col\":\"side\",\"op\":\"IN\",\"values\":[\"BUY\",\"SELL\"]}]}");
        assertEquals(2, spec.clauses().size());
        final Clause first = spec.clauses().get(0);
        assertEquals("price", first.column());
        assertEquals(Op.GTE, first.op());
        assertEquals(List.of("100"), first.values());
        assertEquals(Op.IN, spec.clauses().get(1).op()); // operator name is case-insensitive
        assertEquals(List.of("BUY", "SELL"), spec.clauses().get(1).values());
    }

    @Test
    void emptyClauseArrayIsAllowed() {
        assertTrue(FilterCodec.parse("{\"all\":[]}").clauses().isEmpty());
    }

    @Test
    void parsesTheAnyOrGroup() {
        final FilterSpec spec = FilterCodec.parse(
                "{\"all\":[],\"any\":[{\"col\":\"symbol\",\"op\":\"contains\",\"values\":[\"AAP\"]},"
                        + "{\"col\":\"name\",\"op\":\"contains\",\"values\":[\"AAP\"]}]}");
        assertTrue(spec.clauses().isEmpty());
        assertEquals(2, spec.anyOf().size());
        assertEquals(Op.CONTAINS, spec.anyOf().get(0).op());
    }

    @Test
    void anyDefaultsToEmptyWhenAbsent() {
        assertTrue(FilterCodec.parse("{\"all\":[{\"col\":\"a\",\"op\":\"eq\",\"values\":[\"1\"]}]}").anyOf().isEmpty());
    }

    @Test
    void rejectsNonArrayAny() {
        rejects("{\"all\":[],\"any\":5}");
        rejects("{\"all\":[],\"any\":[7]}");
    }

    @Test
    void rejectsExplicitNullGroups() {
        // An explicit JSON null is a present-but-malformed value, distinct from an absent field: it must
        // be an INVALID_FILTER, not silently treated as "no group" (so a typo can't disable a group).
        rejects("{\"all\":null}");
        rejects("{\"all\":[],\"any\":null}");
    }

    @Test
    void rejectsMalformedOrTrailingJson() {
        rejects("not json{");
        rejects("{\"all\":[]} trailing"); // FAIL_ON_TRAILING_TOKENS
        rejects("{\"all\":[]}{\"all\":[]}");
    }

    @Test
    void rejectsNonObjectRoot() {
        rejects("[]");
        rejects("\"x\"");
        rejects("5");
    }

    @Test
    void rejectsUnsupportedVersion() {
        rejects("{\"v\":2,\"all\":[]}");
        rejects("{\"v\":\"1\",\"all\":[]}");
    }

    @Test
    void rejectsMissingOrNonArrayAll() {
        rejects("{}");
        rejects("{\"all\":5}");
    }

    @Test
    void rejectsMalformedClauses() {
        rejects("{\"all\":[5]}"); // clause not an object
        rejects("{\"all\":[{\"op\":\"eq\",\"values\":[\"x\"]}]}"); // missing col
        rejects("{\"all\":[{\"col\":\"a\",\"values\":[\"x\"]}]}"); // missing op
        rejects("{\"all\":[{\"col\":\"a\",\"op\":\"nope\",\"values\":[\"x\"]}]}"); // unknown op
        rejects("{\"all\":[{\"col\":\"a\",\"op\":\"eq\"}]}"); // missing values
        rejects("{\"all\":[{\"col\":\"a\",\"op\":\"eq\",\"values\":5}]}"); // values not an array
        rejects("{\"all\":[{\"col\":\"a\",\"op\":\"eq\",\"values\":[5]}]}"); // non-string value
    }

    @Test
    void rejectsOversizedJson() {
        rejects("{\"all\":[" + "x".repeat(9000) + "]}");
    }
}
