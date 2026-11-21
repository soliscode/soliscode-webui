/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/**
 * Immutable column-id → typed value map — the cross-SPI currency for record fields
 * (doc 06 §Record model; server-core-modules.md §webui-common). Values are stored as their
 * {@link FieldType} carrier; typed accessors validate the cast. Frozen per minor version.
 *
 * <p>Build with {@link #builder()}; instances are immutable and value-equal. A {@code Patch}
 * carries only changed columns, so a FieldMap may be a partial row.
 *
 * <p>Every accessor returns null for an absent column; a typed accessor throws
 * {@link IllegalArgumentException} when the column holds another carrier type.
 */
public final class FieldMap {

    private static final FieldMap EMPTY = new FieldMap(Collections.emptyMap());

    private final Map<String, Object> values;

    private FieldMap(final Map<String, Object> entries) {
        this.values = entries;
    }

    /**
     * The map with no columns.
     *
     * @return the shared empty instance
     */
    public static FieldMap empty() {
        return EMPTY;
    }

    /**
     * Starts building a map.
     *
     * @return a new, empty builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Whether this map carries a value for a column.
     *
     * @param column the column id
     * @return {@code true} if {@code column} is present; a {@code Patch} omits its unchanged columns
     */
    public boolean has(final String column) {
        return values.containsKey(column);
    }

    /**
     * The column ids this map carries.
     *
     * @return an unmodifiable view of the column ids, in insertion order
     */
    public Set<String> columns() {
        return values.keySet();
    }

    /**
     * The number of columns this map carries.
     *
     * @return the column count; for a partial row, the changed columns only
     */
    public int size() {
        return values.size();
    }

    /**
     * Raw carrier value, or null if absent. Byte arrays are defensively copied.
     *
     * @param column the column id
     * @return the value as its {@link FieldType} carrier, or {@code null} if {@code column} is absent
     */
    public @Nullable Object get(final String column) {
        final Object value = values.get(column);
        return value instanceof final byte[] bytes ? bytes.clone() : value;
    }

    /**
     * The value of a {@code STRING} or {@code ENUM} column (carrier {@code String}).
     *
     * @param column the column id
     * @return the value, or {@code null} if {@code column} is absent
     * @throws IllegalArgumentException if {@code column} holds a value that is not a {@code String}
     */
    public @Nullable String getString(final String column) {
        return cast(column, String.class);
    }

    /**
     * The value of an {@code INT64} or {@code TIMESTAMP} column (carrier {@code Long}).
     *
     * @param column the column id
     * @return the value, or {@code null} if {@code column} is absent
     * @throws IllegalArgumentException if {@code column} holds a value that is not a {@code Long}
     */
    public @Nullable Long getLong(final String column) {
        return cast(column, Long.class);
    }

    /**
     * The value of a {@code FLOAT64} column (carrier {@code Double}).
     *
     * @param column the column id
     * @return the value, or {@code null} if {@code column} is absent
     * @throws IllegalArgumentException if {@code column} holds a value that is not a {@code Double}
     */
    public @Nullable Double getDouble(final String column) {
        return cast(column, Double.class);
    }

    /**
     * The value of a {@code DECIMAL} column (carrier {@code BigDecimal}).
     *
     * @param column the column id
     * @return the value, or {@code null} if {@code column} is absent
     * @throws IllegalArgumentException if {@code column} holds a value that is not a {@code BigDecimal}
     */
    public @Nullable BigDecimal getDecimal(final String column) {
        return cast(column, BigDecimal.class);
    }

    /**
     * The value of a {@code BOOL} column (carrier {@code Boolean}).
     *
     * @param column the column id
     * @return the value, or {@code null} if {@code column} is absent
     * @throws IllegalArgumentException if {@code column} holds a value that is not a {@code Boolean}
     */
    public @Nullable Boolean getBool(final String column) {
        return cast(column, Boolean.class);
    }

    /**
     * The value of a {@code BYTES} column, as a copy the caller may modify.
     *
     * @param column the column id
     * @return a copy of the bytes, or {@code null} if {@code column} is absent
     * @throws IllegalArgumentException if {@code column} holds a value that is not a {@code byte[]}
     */
    public byte @Nullable [] getBytes(final String column) {
        final byte @Nullable [] value = cast(column, byte[].class);
        return value == null ? null : value.clone();
    }

    /**
     * Returns a new map with {@code patch}'s columns overlaid on this one (later wins per field).
     *
     * @param patch the columns to overlay
     * @return the merged map, or this map itself when {@code patch} is empty
     */
    public FieldMap merge(final FieldMap patch) {
        if (patch.values.isEmpty()) {
            return this;
        }
        final Map<String, Object> merged = new LinkedHashMap<>(values);
        merged.putAll(patch.values);
        return new FieldMap(Collections.unmodifiableMap(merged));
    }

    private <T> @Nullable T cast(final String column, final Class<T> type) {
        final Object value = values.get(column);
        if (value == null) {
            return null;
        }
        if (!type.isInstance(value)) {
            throw new IllegalArgumentException(
                    "column '" + column + "' is " + value.getClass().getSimpleName()
                            + ", not " + type.getSimpleName());
        }
        return type.cast(value);
    }

    @Override
    public boolean equals(final Object o) {
        if (!(o instanceof final FieldMap other) || values.size() != other.values.size()) {
            return false;
        }
        for (final Map.Entry<String, Object> e : values.entrySet()) {
            if (!other.values.containsKey(e.getKey())
                    || !valueEquals(e.getValue(), other.values.get(e.getKey()))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int hash = 0;
        for (final Map.Entry<String, Object> e : values.entrySet()) {
            // Order-independent (sum) so equal maps hash equally regardless of insertion order.
            hash += e.getKey().hashCode() ^ valueHash(e.getValue());
        }
        return hash;
    }

    private static boolean valueEquals(final Object a, final Object b) {
        if (a instanceof final byte[] ba && b instanceof final byte[] bb) {
            return Arrays.equals(ba, bb);
        }
        return Objects.equals(a, b);
    }

    private static int valueHash(final Object v) {
        return v instanceof final byte[] bytes ? Arrays.hashCode(bytes) : Objects.hashCode(v);
    }

    @Override
    public String toString() {
        return "FieldMap" + values;
    }

    /** Mutable builder for a {@link FieldMap}; not thread-safe. */
    public static final class Builder {

        private final Map<String, Object> values = new LinkedHashMap<>();

        private Builder() {
        }

        /**
         * Sets a column to a raw carrier value, replacing any earlier value for it. A byte array is
         * copied, so later changes to it do not reach the map. The value is not checked against a
         * {@link FieldType}.
         *
         * @param column the column id
         * @param value the carrier value
         * @return this builder
         * @throws NullPointerException if {@code column} or {@code value} is null
         */
        public Builder put(final String column, final Object value) {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(value, "value");
            // Clone byte arrays on ingress so the caller can't mutate stored state.
            values.put(column, value instanceof final byte[] bytes ? bytes.clone() : value);
            return this;
        }

        /**
         * Sets a column to a {@code STRING} or {@code ENUM} value, replacing any earlier value for it.
         *
         * @param column the column id
         * @param value the value
         * @return this builder
         * @throws NullPointerException if {@code column} or {@code value} is null
         */
        public Builder string(final String column, final String value) {
            return put(column, value);
        }

        /**
         * Sets a column to an {@code INT64} or {@code TIMESTAMP} value, replacing any earlier value for it.
         *
         * @param column the column id
         * @param value the value
         * @return this builder
         * @throws NullPointerException if {@code column} is null
         */
        public Builder int64(final String column, final long value) {
            return put(column, value);
        }

        /**
         * Sets a column to a {@code FLOAT64} value, replacing any earlier value for it.
         *
         * @param column the column id
         * @param value the value
         * @return this builder
         * @throws NullPointerException if {@code column} is null
         */
        public Builder float64(final String column, final double value) {
            return put(column, value);
        }

        /**
         * Sets a column to a {@code DECIMAL} value, replacing any earlier value for it.
         *
         * @param column the column id
         * @param value the value
         * @return this builder
         * @throws NullPointerException if {@code column} or {@code value} is null
         */
        public Builder decimal(final String column, final BigDecimal value) {
            return put(column, value);
        }

        /**
         * Sets a column to a {@code BOOL} value, replacing any earlier value for it.
         *
         * @param column the column id
         * @param value the value
         * @return this builder
         * @throws NullPointerException if {@code column} is null
         */
        public Builder bool(final String column, final boolean value) {
            return put(column, value);
        }

        /**
         * Builds the map from the columns set so far; the builder stays usable.
         *
         * @return an immutable map, or {@link FieldMap#empty()} when no column was set
         */
        public FieldMap build() {
            return values.isEmpty() ? EMPTY
                    : new FieldMap(Collections.unmodifiableMap(new LinkedHashMap<>(values)));
        }
    }
}
