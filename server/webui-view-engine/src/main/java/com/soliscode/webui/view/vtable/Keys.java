/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.HexFormat;
import java.util.List;

import com.soliscode.webui.common.record.RecordKey;

/**
 * Builds composite keys (group-by keys, join keys) from a tuple of column values with an injective,
 * self-delimiting, type-tagged encoding — so distinct value tuples can never collide into one key and
 * {@code byte[]}/null values are handled deterministically. Internal helper for the virtual-table
 * operators.
 */
final class Keys {

    private Keys() {
    }

    /** A {@link RecordKey} over {@code values}, in order — injective across distinct tuples. */
    static RecordKey composite(final List<Object> values) {
        final StringBuilder key = new StringBuilder();
        for (final Object value : values) {
            key.append(encode(value));
        }
        return RecordKey.of(key.toString());
    }

    /** A self-delimiting, type-tagged encoding of one value (length-prefixed strings; delimited scalars). */
    static String encode(final Object value) {
        return switch (value) {
            case null -> "0;";
            case String s -> "s" + s.length() + ':' + s;      // length-prefixed ⇒ delimiter-safe
            case Long l -> "l" + l + ';';
            case Boolean b -> "z" + b + ';';
            case Double d -> "d" + Double.doubleToLongBits(d) + ';';
            case BigDecimal m -> "m" + m.stripTrailingZeros().toPlainString() + ';';
            case byte[] bytes -> "b" + HexFormat.of().formatHex(bytes) + ';';
            default -> "x" + value.getClass().getName() + ':' + value + ';';
        };
    }
}
