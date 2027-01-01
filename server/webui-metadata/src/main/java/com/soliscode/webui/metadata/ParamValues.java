/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.DecimalValues;
import com.soliscode.webui.common.field.ScopeValues;

/**
 * What a declared param's value may BE — the one rule, in the module publish can reach (ADR-0035 §7).
 *
 * <p>Two halves that have to travel together. The <strong>kind</strong> half says which JSON shapes
 * express a declared type; the <strong>coercion</strong> half turns a value into that type or refuses
 * it. Splitting them is how the rule stops working while looking enforced: the motivating case,
 * a `values` entry written as the JSON number {@code 12345678901234567890.12345}, coerces perfectly
 * well — Jackson has already made it a double, so it arrives as the text {@code 1.2345678901234567E19}
 * and parses to a valid BigDecimal within every bound. Only the kind rule refuses it, and only the kind
 * rule notices that the author's scale was gone before anything here could see it.
 *
 * <p>It lives here rather than in the serving tier because publish must apply it and cannot reach that
 * tier — a second implementation in the validator is exactly the two-gate drift #138 was filed for. The
 * serving tier delegates to this.
 *
 * <p>The <strong>wire</strong> path is the deliberate exception: it takes the coercion and NOT the kind
 * check. Every param reaches the server as a string, so a client sending a pid as the text {@code 4821}
 * for an int64 param is the ordinary case, and a kind check there would refuse it.
 */
public final class ParamValues {

    /**
     * The largest precision and scale magnitude a decimal param value may carry.
     *
     * <p>A param is untrusted input reaching a plugin, and the canonical form RENDERS: {@code
     * 1E+2000000000} is thirteen bytes on the wire whose plain string is two billion characters. A
     * param must be a key column and is a user-supplied identity value, so this refuses nothing
     * legitimate — a source's own high-scale NUMERIC is a row concern, and rows are never
     * canonicalised.
     */
    public static final int MAX_DECIMAL_DIGITS = 128;


    /**
     * The longest TEXT an integral param value may arrive as, checked before it is parsed.
     *
     * <p>A bound on the text rather than on the value, because the cost is in the parse. Unifying the
     * integral coercion on {@code BigDecimal} — which is what makes publish and runtime agree about
     * {@code 1.0} — replaced a parse that fails fast on overflow with one that builds the whole
     * number first: measured, a one-million-digit string costs {@code Long.valueOf} 2ms and
     * {@code new BigDecimal(...)} <strong>14.4 seconds</strong>. A client controls that text on the
     * wire, so without this the agreement would have been bought with a thread someone else can pin.
     *
     * <p>64 is far above anything legitimate: {@code Long.MIN_VALUE} is 20 characters, and the widest
     * real spelling of one — a value written with a trailing {@code .0000000000} — is around 30.
     */
    public static final int MAX_INTEGRAL_TEXT = 64;

    /**
     * The longest TEXT a decimal param value may arrive as, checked before it is parsed.
     *
     * <p>The same bound as {@link #MAX_INTEGRAL_TEXT} and for the same reason, and it was missed once:
     * {@link #MAX_DECIMAL_DIGITS} bounds the canonical form, but it can only be applied AFTER the
     * value has been built, and building it is the expensive part. Measured, {@code new
     * BigDecimal(...)} on a million digits costs <strong>24 seconds</strong> — more than the integral
     * case that prompted the first bound, and on the same client-controlled wire path.
     *
     * <p>Much larger than {@link #MAX_DECIMAL_DIGITS} on purpose: a spelling with many trailing zeros
     * canonicalises to something tiny, and refusing {@code 1.} followed by 900 zeros for its LENGTH
     * would refuse a value that is simply {@code 1}. A kilobyte of text parses in well under a
     * millisecond, so the slack costs nothing and keeps the two bounds answering different questions —
     * this one about what it costs to read, the other about what the value is.
     */
    public static final int MAX_DECIMAL_TEXT = 1024;

    /**
     * The longest TEXT a float64 param value may arrive as.
     *
     * <p>Its own bound, and much larger than the others, because a double's PLAIN spelling is long at
     * the small end: measured, {@code 1e-300} written without an exponent is 1051 characters and
     * {@code Double.MIN_VALUE} is 1076 — both of which round-trip exactly. Bounding float64 by the
     * integral limit refused real values, and even the decimal limit would have clipped the smallest
     * of them; a bound that refuses what it is meant to admit is worse than none, because the refusal
     * looks like a malformed value rather than a limit.
     *
     * <p>It can afford the slack: {@code Double.valueOf} is not the amplifier the arbitrary-precision
     * parses are — a million characters measured at 22ms against BigDecimal's 24 seconds — so this
     * bound exists to keep the invariant whole rather than to hold back a cost.
     */
    public static final int MAX_FLOAT_TEXT = 1200;

    /** Scalar types a param may carry — the same set a source column may declare, minus `bytes`. */
    private static final Set<String> TYPES =
            Set.of("string", "int64", "float64", "decimal", "bool", "timestamp");

    private ParamValues() {
    }

    /**
     * Is {@code type} one a param may declare?
     *
     * <p>The vocabulary lives beside the rules that interpret it, for the reason in this class's
     * javadoc: a second copy is the two-gate drift #138 was filed for. {@code TableParams} asks this
     * for a document's `type`, and #197's claim configuration asks it for a claim's declared type —
     * the two are compared against each other at publish, so they cannot be allowed to spell the set
     * differently.
     *
     * @param type a declared param type name, as written in the document
     * @return true for {@code string}, {@code int64}, {@code float64}, {@code decimal}, {@code bool} or
     *     {@code timestamp}
     */
    public static boolean isKnownType(final String type) {
        return TYPES.contains(type);
    }

    /**
     * The known types, for an error message that tells the author what the options were.
     *
     * @return the immutable set of type names {@link #isKnownType} accepts
     */
    public static Set<String> knownTypes() {
        return TYPES;
    }

    /**
     * The CANONICAL value a claim supplies for {@code type}, or null when it supplies none.
     *
     * <p>A claim comes from a TOKEN rather than a document, so it arrives as a plain object and this
     * has two jobs the JSON-node path does not. It returns the coerced value rather than a boolean
     * because the CALLER needs the canonical form: a claim is compared against the previous token's
     * to decide whether a scope moved, and comparing carriers instead of values makes {@code 42} and
     * {@code 42.0} — both accepted for a `float64` — a spurious change that drops every subscription
     * the claim scoped, on every refresh.
     *
     * <ul>
     *   <li><strong>A non-scalar supplies nothing.</strong> A claim is routinely an ARRAY — a Keycloak
     *       group or audience claim is the common case, and the token validator already relies on a
     *       JSON array arriving as a {@code List}. {@link #coerce}'s {@code default} branch would
     *       stringify one to {@code "[EQ1, EQ2]"}: non-null, so it passes every downstream null
     *       check, and a scope value no row can carry.</li>
     *   <li><strong>`string` and `decimal` take the TEXT carrier and only it.</strong> For `string`
     *       because {@code String.valueOf} would otherwise turn the number {@code 42} into a
     *       perfectly non-null {@code "42"}, and the declared type is the whole reason for declaring
     *       it. For `decimal` for the reason {@link #kindMatches} gives a literal: a JSON number has
     *       already lost its scale.</li>
     *   <li><strong>Every other type defers to {@link #coerce}.</strong> Deliberately NOT stricter: an
     *       IdP that emits {@code "4821"} for an `int64` claim is ordinary — it is the same shape the
     *       wire path takes for every param — and refusing it would make such a claim publish clean
     *       and then refuse every subscribe forever. {@code coerce} refuses rather than rounds, so
     *       {@code 1.9} for an `int64` is still rejected.</li>
     * </ul>
     *
     * <p>A null {@code raw} (the token does not carry the claim) supplies nothing: null.
     *
     * @param type the claim's declared param type
     * @param raw  the claim as the token carries it, or null when the token lacks it
     * @return the canonical value, as {@link #coerce} returns it, or null when the claim supplies none
     */
    public static @Nullable Object scalarClaimValue(final String type, final @Nullable Object raw) {
        if (raw == null || raw instanceof Iterable || raw instanceof Map || raw.getClass().isArray()) {
            return null;
        }
        if (("string".equals(type) || "decimal".equals(type)) && !(raw instanceof String)) {
            return null;
        }
        return coerce(type, raw);
    }

    /**
     * Whether a JSON literal's KIND can express {@code type}.
     *
     * <p>{@code decimal} takes the string form and only the string form: a JSON number has already been
     * parsed to a double, so the scale is gone and the scope would silently match no row (#186). It is
     * the one kind whose looser reading is wrong rather than merely absent. {@code float64} additionally
     * requires finiteness — {@code 1e400} is a JSON number whose double is Infinity, which coerces
     * non-null and would otherwise become a scope nobody can name (#188). A null literal matches no type.
     *
     * @param type    the declared param type; an unknown type is treated as {@code string}
     * @param literal the literal as written, or null
     * @return whether the literal's JSON kind can express {@code type}
     */
    public static boolean kindMatches(final String type, final @Nullable JsonNode literal) {
        if (literal == null) {
            return false;
        }
        return switch (type) {
            case "int64", "timestamp" -> literal.isIntegralNumber();
            case "float64" -> literal.isNumber() && Double.isFinite(literal.doubleValue());
            case "decimal" -> literal.isTextual();
            case "bool" -> literal.isBoolean();
            default -> literal.isTextual();
        };
    }

    /**
     * Coerce {@code raw} to {@code type}, or null when it cannot be.
     *
     * <p>The declared type is the authority, not the wire carrier. Refusals rather than roundings
     * throughout: a float64 {@code 1.9} for an int64 param is not a narrower scope, it is a different
     * value, and {@code Boolean.valueOf} would map every non-"true" string to false so that
     * {@code "lol-nope"} resolved to a real scope of {@code false}. A null {@code raw} coerces to null.
     *
     * @param type the declared param type; an unknown type is treated as {@code string}
     * @param raw  the value to coerce, whatever its carrier (a {@code String}, {@code Number} or
     *             {@code Boolean}), or null
     * @return a {@code Long} for {@code int64}/{@code timestamp}, a finite {@code Double} for {@code float64},
     *     a canonical {@code BigDecimal} for {@code decimal}, a {@code Boolean} for {@code bool}, and
     *     {@code String.valueOf(raw)} otherwise; or null when {@code raw} is null or is not a value of
     *     {@code type} within the length bounds
     */
    public static @Nullable Object coerce(final String type, final @Nullable Object raw) {
        if (raw == null) {
            return null;
        }
        final String text = String.valueOf(raw);
        try {
            return switch (type) {
                case "int64", "timestamp" -> exactLong(raw, text);
                // Finiteness is checked HERE, not only in the kind rule, so it holds whatever the
                // value was spelled as: `Double.valueOf("Infinity")` is a perfectly good parse, and a
                // non-finite scope is one no row can carry and no source can serve (#188).
                // Bounded like the others. Not an amplifier on the same scale — a million characters
                // measured at 22ms rather than 24 seconds — but the invariant is "bound
                // client-controlled text before parsing it", and an exception carved out of an
                // invariant is how the invariant stops being one.
                case "float64" -> text.length() > MAX_FLOAT_TEXT && !(raw instanceof Number)
                        ? null
                        : finiteOrNull(raw instanceof final Number number
                                ? number.doubleValue() : Double.parseDouble(text.trim()));
                case "decimal" -> boundedDecimal(text.trim());
                case "bool" -> exactBool(raw, text);
                default -> text;
            };
        } catch (final NumberFormatException | ArithmeticException e) {
            // A value that is not of its declared type is not a narrower scope. ArithmeticException is
            // caught for stripTrailingZeros(), which overflows on a value like 100E+2147483647 — an
            // escape from here leaves the virtual compile at reconcile and takes a whole catalog down.
            return null;
        }
    }

    /**
     * A coerced value as a {@code pattern} constrains it — the ONE rendering, for both sides (#187).
     *
     * <p>A {@code BigDecimal} has two string forms: {@code 1E-7} through {@code toString()} and
     * {@code 0.0000001} through {@code toPlainString()}. Publish checks a {@code literal} param's
     * declared value against its own pattern and the runtime checks a client's value against the
     * same pattern, so the two must render identically or the declaration means different things on
     * either side of a publish. The first version of #187's check used {@code String.valueOf} here
     * and the runtime used {@code toPlainString}, which is exactly the split that already happened
     * once for {@code "values"} — and the comment on the runtime's own renderer predicted it: "leaving
     * each caller to pick would reintroduce the drift this typed signature exists to remove."
     *
     * <p>So the rule lives in the module BOTH callers can reach, and neither has a copy. A pattern on
     * a numeric param therefore constrains the canonical form rather than the digits anyone typed; an
     * author who needs to constrain the spelling wants a {@code string} param.
     *
     * @param value a coerced value, as {@link #coerce} returns it
     * @return a {@code BigDecimal}'s plain string ({@code 0.0000001}, never {@code 1E-7}), or
     *     {@code String.valueOf(value)} for any other value
     */
    public static String constraintText(final Object value) {
        return value instanceof final java.math.BigDecimal decimal
                ? decimal.toPlainString()
                : String.valueOf(value);
    }

    /**
     * Whether a `values` ENTRY's JSON kind is admissible.
     *
     * <p>Narrower than {@link #kindMatches}, and deliberately: an entry enumerates permissible values
     * where a literal SUBSTITUTES one, so the kind only has to be pinned where it destroys information
     * the entry cannot get back. That is `decimal` and only `decimal`, whose scale is gone the moment
     * JSON parses a number. Everything else is decided by the coercion — a JSON `7` on a `string`
     * param is unambiguously {@code "7"}, a JSON {@code "4821"} on an int64 param coerces exactly, and
     * a non-finite `float64` is refused by the coercion whatever it was spelled as, which is stronger
     * than a kind rule that could only ever inspect JSON numbers.
     *
     * <p>Applying the full literal rule here was an unversioned tightening: `values: [7]` on a string
     * param published cleanly before this change, because the entry was read with {@code asText()}.
     * Refusing it now would break documents outside this repo for no defect — and for a BUNDLED
     * document a publish refusal is not an error, it is a server that will not boot.
     *
     * <p>A null entry is not admissible: false.
     *
     * @param type  the declared param type
     * @param entry one {@code values[]} entry, or null
     * @return false for a Java null, an array, an object or a missing node, and for a non-string entry on a
     *     {@code decimal} param; true otherwise (including a JSON {@code null} on a non-decimal param)
     */
    public static boolean entryKindMatches(final String type, final @Nullable JsonNode entry) {
        if (entry == null || !entry.isValueNode()) {
            return false;
        }
        // Only `decimal`. An earlier version also delegated `float64` here for its finiteness
        // clause, which refused `values: ["1.5"]` — a declaration that publishes cleanly on main and
        // matches perfectly well, the same unversioned break as the int64 string case. Finiteness now
        // lives in the coercion, where it holds for every spelling rather than only for JSON numbers,
        // so the kind rule is left with the one type whose JSON kind destroys information.
        return "decimal".equals(type) ? kindMatches(type, entry) : true;
    }

    /**
     * Kind check and coercion together, for a declared literal or enumeration entry: the value, or
     * null when the literal's kind cannot express {@code type} or it does not coerce.
     *
     * @param type    the declared param type
     * @param literal the literal or entry as written
     * @return the coerced value, as {@link #coerce} returns it, or null
     */
    public static @Nullable Object fromLiteral(final String type, final JsonNode literal) {
        if (!kindMatches(type, literal)) {
            return null;
        }
        final Object raw;
        if (literal.isIntegralNumber()) {
            // numberValue(), NOT asLong(): a BigIntegerNode truncates, so LONG_MAX+1 would arrive as a
            // negative long and pin a scope nobody wrote. exactLong exists to refuse that, and never
            // sees the original if this narrows first.
            raw = literal.numberValue();
        } else if (literal.isFloatingPointNumber()) {
            raw = literal.decimalValue();
        } else if (literal.isBoolean()) {
            raw = literal.asBoolean();
        } else {
            raw = literal.asText("");
        }
        return coerce(type, raw);
    }

    /**
     * A canonical decimal within bounds, or null.
     *
     * <p>The bound sits between the STRIP and the RENDER. Stripping neither expands digits nor throws
     * on the amplifying value, and checking after it lets a spelling the canonical form erases through
     * — {@code 1.} followed by 130 zeros has scale 131 and is just {@code 1}. But {@code
     * toPlainString()} is the amplifier, so bounding after the whole canonical form is built is an
     * OutOfMemoryError rather than a rejection.
     */
    private static @Nullable Object boundedDecimal(final String text) {
        // A PARAM's population: an identity value someone typed. The row population is different and
        // lives with its own caller — see DecimalValues.
        final BigDecimal parsed = DecimalValues.parseBounded(text, MAX_DECIMAL_TEXT);
        if (parsed == null) {
            return null;   // too long to read, or not a decimal — see MAX_DECIMAL_TEXT
        }
        final BigDecimal stripped = parsed.stripTrailingZeros();
        if (stripped.precision() > MAX_DECIMAL_DIGITS
                || Math.abs((long) stripped.scale()) > MAX_DECIMAL_DIGITS) {
            return null;
        }
        return ScopeValues.canonical(stripped);
    }

    /** A double, or null when it is not finite — NaN and the infinities are not scopes. */
    private static @Nullable Object finiteOrNull(final double value) {
        return Double.isFinite(value) ? value : null;
    }

    /**
     * A long, or null — never a truncation and never an overflow.
     *
     * <p>Both the Number and the String path go through {@code BigDecimal.longValueExact()}, and they
     * have to agree: a `values` entry is validated at publish from its JSON node (so {@code [1.0]}
     * arrives as a {@code Double}) but stored and re-read as TEXT (so it comes back as {@code "1.0"}).
     * With {@code Long.valueOf} on the string side those two answers differed — publish accepted the
     * entry and the runtime could never coerce it, leaving a silently dead enumeration member on the
     * far side of a gate that had just approved it. The BigDecimal route answers the same for both and
     * still refuses what it should: {@code 1.5} is not an integer, and {@code 99999999999999999999}
     * does not fit.
     */
    private static @Nullable Object exactLong(final Object raw, final String text) {
        if (raw instanceof final Long value) {
            return value;
        }
        if (raw instanceof final Integer value) {
            return value.longValue();
        }
        final String digits = raw instanceof final Number number ? number.toString() : text.trim();
        if (digits.length() > MAX_INTEGRAL_TEXT) {
            return null;   // refuse before parsing — see MAX_INTEGRAL_TEXT
        }
        return new BigDecimal(digits).longValueExact();
    }

    /** A boolean, or null for anything that is not exactly `true` or `false`. */
    private static @Nullable Object exactBool(final Object raw, final String text) {
        if (raw instanceof final Boolean value) {
            return value;
        }
        final String trimmed = text.trim();
        if ("true".equalsIgnoreCase(trimmed)) {
            return true;
        }
        if ("false".equalsIgnoreCase(trimmed)) {
            return false;
        }
        return null;
    }

    /**
     * An enumeration entry's value, by its own (narrower) kind rule and the shared coercion, or null.
     *
     * @param type  the declared param type
     * @param entry one {@code values[]} entry
     * @return the coerced value, as {@link #coerce} returns it, or null when the entry is not admissible
     *     ({@link #entryKindMatches}) or does not coerce
     */
    public static @Nullable Object fromEntry(final String type, final JsonNode entry) {
        if (!entryKindMatches(type, entry)) {
            return null;
        }
        return coerce(type, entry.isTextual() ? entry.asText() : entry.numberValue() != null
                ? entry.numberValue() : entry.asText());
    }
}
