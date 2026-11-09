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

    public static FieldMap empty() {
        return EMPTY;
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean has(final String column) {
        return values.containsKey(column);
    }

    public Set<String> columns() {
        return values.keySet();
    }

    public int size() {
        return values.size();
    }

    /** Raw carrier value, or null if absent. Byte arrays are defensively copied. */
    public @Nullable Object get(final String column) {
        final Object value = values.get(column);
        return value instanceof final byte[] bytes ? bytes.clone() : value;
    }

    public @Nullable String getString(final String column) {
        return cast(column, String.class);
    }

    public @Nullable Long getLong(final String column) {
        return cast(column, Long.class);
    }

    public @Nullable Double getDouble(final String column) {
        return cast(column, Double.class);
    }

    public @Nullable BigDecimal getDecimal(final String column) {
        return cast(column, BigDecimal.class);
    }

    public @Nullable Boolean getBool(final String column) {
        return cast(column, Boolean.class);
    }

    public byte @Nullable [] getBytes(final String column) {
        final byte @Nullable [] value = cast(column, byte[].class);
        return value == null ? null : value.clone();
    }

    /** Returns a new map with {@code patch}'s columns overlaid on this one (later wins per field). */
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

        public Builder put(final String column, final Object value) {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(value, "value");
            // Clone byte arrays on ingress so the caller can't mutate stored state.
            values.put(column, value instanceof final byte[] bytes ? bytes.clone() : value);
            return this;
        }

        public Builder string(final String column, final String value) {
            return put(column, value);
        }

        public Builder int64(final String column, final long value) {
            return put(column, value);
        }

        public Builder float64(final String column, final double value) {
            return put(column, value);
        }

        public Builder decimal(final String column, final BigDecimal value) {
            return put(column, value);
        }

        public Builder bool(final String column, final boolean value) {
            return put(column, value);
        }

        public FieldMap build() {
            return values.isEmpty() ? EMPTY
                    : new FieldMap(Collections.unmodifiableMap(new LinkedHashMap<>(values)));
        }
    }
}
