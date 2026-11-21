/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code scalarClaimValue}: what a TOKEN's claim supplies for a declared type (#197).
 *
 * <p>A matrix with an expected outcome per cell, because the cells pull in two directions and getting
 * either wrong is a defect with a different shape:
 *
 * <ul>
 *   <li><strong>Too permissive</strong> and a claim becomes a scope value no row carries — an array
 *       stringified to {@code "[EQ1, EQ2]"}, or the number {@code 42} satisfying a `string`
 *       declaration. Non-null, so every downstream check passes; an empty panel with nothing
 *       logged.</li>
 *   <li><strong>Too strict</strong> and an ordinary IdP cannot be used at all. Many issuers emit every
 *       custom attribute as a string, so refusing {@code "4821"} for an `int64` claim would let a
 *       document publish clean and then refuse every subscribe forever.</li>
 * </ul>
 *
 * <p>The return is the CANONICAL value rather than a boolean, because the claim-change diff compares
 * these: if {@code 42} and {@code 42.0} came back as different things, a re-spelling would drop every
 * subscription the claim scoped.
 */
final class ParamValuesClaimKindTest {

    @Test
    void anArraySuppliesNothingForEveryDeclaredType() {
        final Object array = List.of("EQ1", "EQ2");
        for (final String type : ParamValues.knownTypes()) {
            assertNull(ParamValues.scalarClaimValue(type, array),
                    "an array claim must supply nothing as " + type);
        }
        assertEquals("[EQ1, EQ2]", String.valueOf(array),
                "pinning WHY: this is the non-null scope value that would otherwise have been built");
    }

    @Test
    void anObjectAndNullSupplyNothing() {
        for (final String type : ParamValues.knownTypes()) {
            assertNull(ParamValues.scalarClaimValue(type, Map.of("desk", "EQ1")));
            assertNull(ParamValues.scalarClaimValue(type, null));
        }
    }

    @Test
    void aStringSuppliesAString() {
        assertEquals("EQ1", ParamValues.scalarClaimValue("string", "EQ1"));
    }

    @Test
    void aNumberDoesNotSatisfyAStringDeclaration() {
        // THE too-permissive cell. coerce would make this "42" and scope by a desk nobody is on.
        assertNull(ParamValues.scalarClaimValue("string", 42L),
                "a numeric claim must not satisfy a string declaration");
        assertNull(ParamValues.scalarClaimValue("string", 1.5d));
        assertNull(ParamValues.scalarClaimValue("string", Boolean.TRUE),
                "nor a boolean — String.valueOf(true) is a fine non-null string");
    }

    @Test
    void aTextualCarrierIsAcceptedForANumericDeclaration() {
        // THE too-strict cell, and the one an earlier version of this rule got wrong: an IdP emitting
        // every attribute as a string is ordinary, and it is the same shape the wire path takes.
        assertEquals(4821L, ParamValues.scalarClaimValue("int64", "4821"));
        assertEquals(4821L, ParamValues.scalarClaimValue("timestamp", "4821"));
        assertEquals(1.5d, ParamValues.scalarClaimValue("float64", "1.5"));
        assertEquals(Boolean.TRUE, ParamValues.scalarClaimValue("bool", "true"));
    }

    @Test
    void coerceStillRefusesRatherThanRounds() {
        assertNull(ParamValues.scalarClaimValue("int64", 1.9d),
                "1.9 for an int64 is a different value, not a narrower one");
        assertNull(ParamValues.scalarClaimValue("int64", "not-a-number"));
        assertNull(ParamValues.scalarClaimValue("bool", "lol-nope"),
                "Boolean.valueOf would map every non-'true' string to false — a real scope of false");
        assertNull(ParamValues.scalarClaimValue("float64", Double.POSITIVE_INFINITY),
                "a non-finite scope is one no row can carry (#188)");
    }

    @Test
    void decimalTakesTheTextCarrierAndOnlyIt() {
        // Same rule kindMatches applies to a literal, for the same reason: a JSON number has already
        // lost the scale, so accepting one would make the claim path looser than the document path.
        assertEquals(new BigDecimal("1.5"), ParamValues.scalarClaimValue("decimal", "1.50"));
        assertNull(ParamValues.scalarClaimValue("decimal", 1.5d),
                "a JSON number must not satisfy a decimal declaration");
        assertNull(ParamValues.scalarClaimValue("decimal", 150L));
    }

    @Test
    void theValueIsCANONICALSoARespellingIsNotAChange() {
        // The property the claim-change diff rests on: two spellings of one logical value must come
        // back EQUAL, or an issuer that varies them drops every scoped subscription on every refresh.
        assertEquals(ParamValues.scalarClaimValue("decimal", "1.50"),
                ParamValues.scalarClaimValue("decimal", "1.5"),
                "stripTrailingZeros makes these one scope");
        assertEquals(ParamValues.scalarClaimValue("int64", "4821"),
                ParamValues.scalarClaimValue("int64", 4821L),
                "a numeric string and a number are one int64 scope");
        assertEquals(ParamValues.scalarClaimValue("float64", 42L),
                ParamValues.scalarClaimValue("float64", 42.0d),
                "an integral and a fractional spelling are one float64 scope");
    }
}
