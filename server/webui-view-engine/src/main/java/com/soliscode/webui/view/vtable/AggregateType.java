/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

/**
 * The carrier type of an aggregate's output column, declared up front (from the virtual table's metadata
 * schema) rather than learned from the first data value — so the output is deterministically typed even
 * across heterogeneous or null inputs. {@link #LONG} sums convert exactly (overflow fails loudly rather
 * than silently wrapping).
 */
public enum AggregateType {
    /** A {@code Long}: a sum converts exactly (overflow or a fraction fails), an average rounds half-up. */
    LONG,
    /** A {@code Double}; an average divides at {@code DECIMAL64} precision. */
    DOUBLE,
    /** A {@code BigDecimal}, emitted unrounded for a sum; an average divides at {@code DECIMAL64} precision. */
    DECIMAL
}
