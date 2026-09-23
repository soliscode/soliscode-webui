package com.soliscode.webui.common.field;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Objects;

/**
 * Whether a row's value falls inside a scope's (ADR-0035 §7, #186).
 *
 * <p>This exists because a scope value and a row value are canonicalised differently ON PURPOSE. A
 * scope's `decimal` is canonical by construction, so that one logical scope is one map key; a row's is
 * whatever the source produced, because that is what the client displays — a price column declared
 * without a `format` must not start rendering {@code 1.50} as {@code 1.5}. The two therefore cannot be
 * compared with {@code equals}: {@code BigDecimal.equals} compares SCALE, so a canonical {@code 1.5}
 * would never match a row's {@code 1.50}, and the panel renders empty with nothing logged.
 *
 * <p>It lives here, beside {@link FieldMap} and its own value equality, because four call sites across
 * three modules make this comparison and a rule enforced in four places is a rule that will drift. The
 * {@code filter} channel had already answered the same question the other way (an {@code EQ} on a
 * decimal column compiles to {@code compareTo}), so before this, {@code params} and {@code filter}
 * disagreed about what equalling a decimal means.
 */
public final class ScopeValues {

    /**
     * The longest TEXT a decimal value may arrive as, on any path, checked before it is parsed.
     *
     * <p>Here rather than beside the param-value rules because two modules need the same number and
     * neither can see the other: the metadata module bounds a param value at publish and on the wire,
     * and the Kafka transport bounds a record's decimal at bus decode. A constant copied into the
     * second is the two-gate drift #138 was filed for.
     *
     * <p>The bound is on the TEXT and is checked before the parse, because the parse is the cost:
     * measured on this JDK, {@code new BigDecimal(...)} on a million digits takes <strong>24
     * seconds</strong>. A bound on the resulting VALUE — its precision and scale — answers a
     * different question and can only be applied to something already built.
     *
     * <p>Deliberately slack. A spelling with hundreds of trailing zeros canonicalises to something
     * tiny, and refusing {@code 1.} followed by 900 zeros for its LENGTH would refuse the value 1. A
     * kilobyte of digits parses in well under a millisecond, so the slack costs nothing.
     */
    public static final int MAX_DECIMAL_TEXT = 1024;

    private ScopeValues() {
    }

    /**
     * Whether {@code rowValue} satisfies {@code scopeValue}.
     *
     * <p>Three properties are pinned, because the earliest caller in the chain has no schema to consult
     * and so cannot assume anything about either operand:
     *
     * <ul>
     *   <li>the numeric branch requires <strong>both</strong> operands to be {@code BigDecimal} — a
     *       plugin that puts a {@code Double} or a {@code String} in a decimal column gets a false, not
     *       a {@code ClassCastException} thrown out of the ingest path while it holds the table's write
     *       lock;
     *   <li>anything else falls back to the same value equality {@link FieldMap} uses, so {@code byte[]}
     *       keeps comparing by content rather than identity;
     *   <li>a null row value is <strong>never</strong> in scope. An absent column is out of scope, which
     *       is the fail-closed direction and the behaviour the ingest guard already relies on.
     * </ul>
     *
     * <p>{@code float64} is deliberately NOT given a numeric branch. {@code Double.compare(-0.0, 0.0)}
     * is not zero, so {@code filter} keeps the two apart; unifying them here would make {@code params}
     * and {@code filter} disagree about float64 exactly as they disagreed about decimal.
     */
    public static boolean matches(final Object rowValue, final Object scopeValue) {
        if (rowValue == null) {
            return false;
        }
        if (rowValue instanceof final BigDecimal row && scopeValue instanceof final BigDecimal scope) {
            return row.compareTo(scope) == 0;
        }
        if (rowValue instanceof final byte[] row && scopeValue instanceof final byte[] scope) {
            return Arrays.equals(row, scope);
        }
        return Objects.equals(rowValue, scopeValue);
    }

    /**
     * The canonical form of a scope value, or the value unchanged when its type has none (#186).
     *
     * <p>Canonical means: two spellings of one scope are {@code equals} and hash alike, AND the form
     * survives this project's decimal wire carrier, which encodes with {@code toPlainString()} and
     * decodes with {@code new BigDecimal(String)}. A bare {@code stripTrailingZeros()} fails the second
     * half — it gives {@code 100} a NEGATIVE scale, which comes back as scale-0 and unequal — so the
     * plain string is re-parsed to pin a non-negative scale. This is also the form the composite-key
     * encoder already uses for group-by and join identity, so there is one canonical decimal in the
     * codebase rather than two.
     *
     * <p>Idempotent, which is what lets a decoder re-apply it without becoming a second dialect.
     *
     * <p><strong>Not safe on an unbounded value.</strong> {@code toPlainString()} is an amplifier —
     * {@code 1E+2000000000} renders as a two-billion-character String — so a caller taking untrusted
     * input bounds the value's precision and scale FIRST, between the strip and this render. Callers
     * that already hold a bounded value (a decoder re-canonicalising one this server produced) can use
     * it directly.
     *
     * @throws ArithmeticException if stripping overflows the scale; callers coerce inside a guard that
     *     already fails closed on it, and an escape at reconcile would take a whole catalog down.
     */
    /**
     * Parse a decimal whose text is within {@link #MAX_DECIMAL_TEXT}, or null when it is not.
     *
     * <p>Parses only — it does NOT canonicalise, and the distinction matters. A scope value is
     * canonical so that one logical scope is one map key; a ROW's decimal keeps whatever scale its
     * source produced, because that is the value the client displays. A caller decoding rows wants
     * this; a caller building a scope wants this and then {@link #canonical}.
     */
    public static java.math.BigDecimal parseBounded(final String text) {
        if (text == null || text.length() > MAX_DECIMAL_TEXT) {
            return null;
        }
        try {
            return new java.math.BigDecimal(text);
        } catch (final NumberFormatException notADecimal) {
            return null;
        }
    }

    public static Object canonical(final Object value) {
        return value instanceof final BigDecimal decimal
                ? new BigDecimal(decimal.stripTrailingZeros().toPlainString())
                : value;
    }
}
