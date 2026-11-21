/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.math.BigDecimal;

import org.jspecify.annotations.Nullable;

/**
 * Reading a decimal from text that someone else wrote, without letting the reading cost more than the
 * value is worth.
 *
 * <p>Two costs, and they need two different bounds. <strong>Parsing</strong> is superlinear in the
 * digit count — measured on this JDK, {@code new BigDecimal(String)} takes 0.4ms at a thousand digits,
 * 109ms at 65k, and 15 SECONDS at a million. <strong>Rendering</strong> is superlinear in the SCALE
 * and is far worse per byte: {@code 1E-2000000000} is thirteen characters whose
 * {@code toPlainString()} is two billion, which is an {@code OutOfMemoryError} — an {@code Error}, so
 * a {@code catch (RuntimeException)} does not hold it. A bound on the text does not bound the scale
 * and vice versa.
 *
 * <p>The bounds themselves live with their CALLERS, not here, and that is the point of the shape. A
 * param value is an identity value a user typed; a row value came out of a database column. They are
 * different populations with different legitimate maxima, and a constant chosen for one of them is
 * wrong for the other — borrowing a param's bound for a row is how a codec came to write records it
 * would refuse to read. This class owns the mechanism; a caller states its own population.
 */
public final class DecimalValues {

    private DecimalValues() {
    }

    /**
     * Parse a decimal whose text is within {@code maxText}, or null (also for null text).
     *
     * <p>Bounds the text BEFORE parsing, because the parse is the cost being bounded. For a caller
     * that will go on to render the value, see the three-argument form — this one leaves the scale
     * unbounded, which is safe only if nothing downstream calls {@code toPlainString()}.
     *
     * @param text the decimal's text, as {@code new BigDecimal(String)} reads it; may be null
     * @param maxText the longest text, in characters, that is parsed; longer text yields null unparsed
     * @return the decimal, or {@code null} if {@code text} is null, longer than {@code maxText}, or not a
     *     decimal
     */
    public static @Nullable BigDecimal parseBounded(final @Nullable String text, final int maxText) {
        if (text == null || text.length() > maxText) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (final NumberFormatException notADecimal) {
            return null;
        }
    }

    /**
     * Parse a decimal within both bounds, or null (also for null text).
     *
     * <p>{@code maxScale} bounds the magnitude in BOTH directions, because either sign renders: a
     * scale of +2e9 and one of -2e9 are each two billion characters of plain string.
     *
     * @param text the decimal's text, as {@code new BigDecimal(String)} reads it; may be null
     * @param maxText the longest text, in characters, that is parsed; longer text yields null unparsed
     * @param maxScale the largest absolute {@link BigDecimal#scale()} accepted
     * @return the decimal, or {@code null} if {@code text} is null, longer than {@code maxText}, not a
     *     decimal, or of a scale whose absolute value exceeds {@code maxScale}
     */
    public static @Nullable BigDecimal parseBounded(
            final @Nullable String text, final int maxText, final int maxScale) {
        final BigDecimal parsed = parseBounded(text, maxText);
        return parsed == null || Math.abs((long) parsed.scale()) > maxScale ? null : parsed;
    }
}
