/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

/**
 * The eight scalar field types carried across the framework (doc 06 §Record model). The wire
 * protocol (doc 08) and plugin SPI map onto these; {@link FieldMap} stores values as their
 * canonical Java carrier per type.
 */
public enum FieldType {
    /** UTF-8 string; carrier {@code String}. */
    STRING,
    /** 64-bit signed integer; carrier {@code Long}. */
    INT64,
    /** IEEE-754 double; carrier {@code Double}. */
    FLOAT64,
    /** Exact decimal (price-safe, OQ6); carrier {@code java.math.BigDecimal}. */
    DECIMAL,
    /** Boolean; carrier {@code Boolean}. */
    BOOL,
    /** Epoch microseconds; carrier {@code Long}. */
    TIMESTAMP,
    /** Enumerated value (string label); carrier {@code String}. */
    ENUM,
    /** Opaque bytes; carrier {@code byte[]}. */
    BYTES
}
