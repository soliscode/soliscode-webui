/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.math.BigDecimal;
import java.util.Map;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FieldMapTest {

    @Test
    void typedAccessorsRoundTrip() {
        final FieldMap fm = FieldMap.builder()
                .string("symbol", "AAPL")
                .decimal("bid", new BigDecimal("187.42"))
                .int64("volume", 1_000L)
                .float64("ratio", 1.5)
                .bool("halted", false)
                .build();

        assertEquals("AAPL", fm.getString("symbol"));
        assertEquals(new BigDecimal("187.42"), fm.getDecimal("bid"));
        assertEquals(1_000L, fm.getLong("volume"));
        assertEquals(1.5, fm.getDouble("ratio"));
        assertEquals(Boolean.FALSE, fm.getBool("halted"));
        assertEquals(5, fm.size());
        assertTrue(fm.has("symbol"));
        assertFalse(fm.has("nope"));
        assertNull(fm.getString("nope"));
    }

    @Test
    void wrongTypeAccessorThrows() {
        final FieldMap fm = FieldMap.builder().string("symbol", "AAPL").build();
        assertThrows(IllegalArgumentException.class, () -> fm.getLong("symbol"));
    }

    @Test
    void mergeOverlaysChangedFieldsLastWins() {
        final FieldMap base = FieldMap.builder().string("symbol", "AAPL").int64("v", 1L).build();
        final FieldMap patch = FieldMap.builder().int64("v", 2L).build();
        final FieldMap merged = base.merge(patch);

        assertEquals("AAPL", merged.getString("symbol"));
        assertEquals(2L, merged.getLong("v"));
        assertEquals(1L, base.getLong("v"), "merge must not mutate the original");
        assertEquals(base, base.merge(FieldMap.empty()), "empty merge returns same content");
    }

    @Test
    void bytesAreDefensivelyCopied() {
        final byte[] raw = {1, 2, 3};
        final FieldMap fm = FieldMap.builder().put("blob", raw).build();
        final byte[] out = fm.getBytes("blob");
        assertArrayEquals(raw, out);
        out[0] = 9;
        assertArrayEquals(new byte[] {1, 2, 3}, fm.getBytes("blob"), "stored bytes must be isolated");
    }

    @Test
    void emptyIsSingletonAndEqualByValue() {
        assertEquals(FieldMap.empty(), FieldMap.builder().build());
        assertEquals(FieldMap.empty().hashCode(), FieldMap.builder().build().hashCode());
        assertEquals(0, FieldMap.empty().size());
    }

    @Test
    void byteValuesCompareAndHashByContent() {
        final FieldMap a = FieldMap.builder().put("blob", new byte[] {1, 2, 3}).build();
        final FieldMap b = FieldMap.builder().put("blob", new byte[] {1, 2, 3}).build();
        final FieldMap c = FieldMap.builder().put("blob", new byte[] {1, 2, 9}).build();
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertNotEquals(a, FieldMap.builder().put("blob", new byte[] {1, 2, 3}).int64("x", 1).build());
        assertNotEquals(a, "not a field map");
    }

    @Test
    void rawGetReturnsACopyForBytes() {
        final FieldMap fm = FieldMap.builder().put("blob", new byte[] {1, 2, 3}).build();
        final Object raw = fm.get("blob");
        assertInstanceOf(byte[].class, raw);
        ((byte[]) raw)[0] = 9;
        assertArrayEquals(new byte[] {1, 2, 3}, (byte[]) fm.get("blob"));
        assertEquals("AAPL", FieldMap.builder().string("s", "AAPL").build().get("s"));
        assertNull(fm.get("missing"));
    }

    @Property
    void buildThenReadBackPreservesEntries(@ForAll @Size(max = 12) final Map<String, Long> entries) {
        final FieldMap.Builder b = FieldMap.builder();
        entries.forEach(b::int64);
        final FieldMap fm = b.build();
        assertEquals(entries.size(), fm.size());
        entries.forEach((k, v) -> assertEquals(v, fm.getLong(k)));
    }

    /**
     * Two maps differing only in the TYPE of a numeric value are not equal.
     *
     * <p>Pinned because a caller can express both — {@code put(String, Object)} takes an
     * {@code Integer}, {@code int64} makes a {@code Long} — and because ADR-0035 slice 9 turns this
     * into a silent no-op: a data source that REBUILDS the scope it was handed rather than passing it
     * back matches nothing, and the specified behaviour for an unmatched scope is silence.
     */
    @Test
    void mapsDifferingOnlyInNUMERICTYPEAreNotEqual() {
        final FieldMap asLong = FieldMap.builder().int64("n", 1).build();
        final FieldMap asInt = FieldMap.builder().put("n", Integer.valueOf(1)).build();

        assertNotEquals(asLong, asInt, "1L and 1 are different values to Objects.equals");
        // ...and they HASH THE SAME, because Integer(1) and Long(1) both hash to 1. That is legal and
        // it is why the mismatch is silent rather than loud: a keyed lookup finds the right bucket and
        // then fails equals, so the caller sees a miss with nothing to distinguish it from an absent
        // key. Asserted, because an earlier version of this test assumed the opposite.
        // An OBSERVATION about why the miss is silent, not a contract: a `hashCode` that mixed the
        // carrier type in would separate the buckets and change nothing anyone can see, because the
        // lookup would still miss. Asserted only so the reasoning above is checked rather than assumed.
        assertEquals(asLong.hashCode(), asInt.hashCode(),
                "today they collide, which is why only equals separates them");
    }

}
