package com.soliscode.webui.metadata;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code isScalarOfKind}: the kind rule for a value that came from a TOKEN rather than a document
 * (#197).
 *
 * <p>Written as a matrix with an expected outcome per cell, because the two interesting cells are the
 * ones a "reject non-scalars" filter alone would still get wrong: a number and a boolean are both
 * scalars, and {@code coerce}'s {@code default} branch would stringify either into a perfectly
 * non-null `string` scope value. A claim's declared type is the whole reason for declaring it — if it
 * does not constrain the value, the configuration is decoration.
 *
 * <p>Every false here is a REFUSAL at the inject site, which {@code ScopeResolver} already turns into
 * a named rejection. A true that should be false is the #197 shape one layer up: a scope value no row
 * carries, an empty panel, and nothing logged.
 */
final class ParamValuesClaimKindTest {

    /** The carriers a JWT claim actually arrives as, per the token validator's own usage. */
    private static final Object A_STRING = "EQ1";
    private static final Object AN_INT = 42L;
    private static final Object A_DOUBLE = 1.5d;
    private static final Object A_BOOL = Boolean.TRUE;
    private static final Object AN_ARRAY = List.of("EQ1", "EQ2");
    private static final Object AN_OBJECT = Map.of("desk", "EQ1");

    @Test
    void anArrayIsRefusedForEveryDeclaredType() {
        // The motivating case. A Keycloak group/audience claim is an array, and the validator already
        // relies on a JSON array arriving as a List. Stringified it becomes "[EQ1, EQ2]" — non-null,
        // so every downstream null check passes, and no row carries it.
        for (final String type : ParamValues.knownTypes()) {
            assertFalse(ParamValues.isScalarOfKind(type, AN_ARRAY),
                    "an array claim must be refused as " + type);
        }
        assertEquals("[EQ1, EQ2]", String.valueOf(AN_ARRAY),
                "pinning WHY this matters: the stringification that would otherwise have happened");
    }

    @Test
    void anObjectIsRefusedForEveryDeclaredType() {
        for (final String type : ParamValues.knownTypes()) {
            assertFalse(ParamValues.isScalarOfKind(type, AN_OBJECT),
                    "an object claim must be refused as " + type);
        }
    }

    @Test
    void nullIsRefusedForEveryDeclaredType() {
        for (final String type : ParamValues.knownTypes()) {
            assertFalse(ParamValues.isScalarOfKind(type, null),
                    "an absent claim must be refused as " + type);
        }
    }

    @Test
    void aStringSatisfiesStringAndDecimalOnly() {
        assertTrue(ParamValues.isScalarOfKind("string", A_STRING));
        // `decimal` takes the string form and ONLY the string form, exactly as kindMatches requires of
        // a literal: a number has already lost its scale.
        assertTrue(ParamValues.isScalarOfKind("decimal", "1.50"));
        assertFalse(ParamValues.isScalarOfKind("int64", A_STRING));
        assertFalse(ParamValues.isScalarOfKind("float64", A_STRING));
        assertFalse(ParamValues.isScalarOfKind("bool", A_STRING));
        assertFalse(ParamValues.isScalarOfKind("timestamp", A_STRING));
    }

    @Test
    void aNumberDoesNotSatisfyString() {
        // THE cell a non-scalar filter alone would miss: `desk: 42` against a `string` declaration.
        // coerce would make it "42" and the subscription would be scoped by a desk nobody is on.
        assertFalse(ParamValues.isScalarOfKind("string", AN_INT),
                "a numeric claim must not satisfy a string declaration");
        assertFalse(ParamValues.isScalarOfKind("string", A_DOUBLE));
        assertFalse(ParamValues.isScalarOfKind("decimal", AN_INT),
                "and not decimal either — the scale is already gone");
    }

    @Test
    void aBooleanDoesNotSatisfyString() {
        // The other such cell: String.valueOf(true) is "true", a fine non-null string.
        assertFalse(ParamValues.isScalarOfKind("string", A_BOOL),
                "a boolean claim must not satisfy a string declaration");
        assertTrue(ParamValues.isScalarOfKind("bool", A_BOOL));
    }

    @Test
    void integralsSatisfyInt64AndTimestampAcrossTheCarriersNimbusUses() {
        for (final String type : List.of("int64", "timestamp")) {
            assertTrue(ParamValues.isScalarOfKind(type, 42L), type + " from a Long");
            assertTrue(ParamValues.isScalarOfKind(type, 42), type + " from an Integer");
            assertTrue(ParamValues.isScalarOfKind(type, BigInteger.valueOf(42)), type + " from BigInteger");
            assertFalse(ParamValues.isScalarOfKind(type, A_DOUBLE),
                    type + " must refuse a fractional number: 1.9 is a different value, not a narrower one");
        }
    }

    @Test
    void float64RefusesANonFiniteNumber() {
        assertTrue(ParamValues.isScalarOfKind("float64", A_DOUBLE));
        assertTrue(ParamValues.isScalarOfKind("float64", 42L), "an integral number is a fine float64");
        // Same rule kindMatches applies to a literal (#188): a non-finite scope is one no row can
        // carry and no source can serve.
        assertFalse(ParamValues.isScalarOfKind("float64", Double.POSITIVE_INFINITY));
        assertFalse(ParamValues.isScalarOfKind("float64", Double.NaN));
    }

    @Test
    void theRuleAgreesWithKindMatchesWhereBothApply() {
        // Two carriers of one rule, so they must not drift: a BigDecimal is the coerced form of a
        // decimal param, and the string is the only accepted INPUT form on both paths.
        assertTrue(ParamValues.isScalarOfKind("decimal", "1.50"));
        assertFalse(ParamValues.isScalarOfKind("decimal", new BigDecimal("1.50")),
                "decimal arrives as text on both paths; accepting a BigDecimal here would make the "
                        + "claim path looser than the document path");
    }
}
