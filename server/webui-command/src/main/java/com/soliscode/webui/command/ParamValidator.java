package com.soliscode.webui.command;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.soliscode.webui.common.field.FieldType;

/**
 * A precompiled, allocation-free validator for one command parameter (command-router.md §Validation):
 * carrier type, required-ness, allowed enum values, and numeric bounds. {@link #validate} checks a single
 * bound value (the {@code FieldMap} carrier) and returns an error message, or empty if it passes.
 */
public record ParamValidator(String id, FieldType type, boolean required, Set<String> enumValues,
        BigDecimal minimum, BigDecimal maximum) {

    public ParamValidator {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        if (id.isBlank()) {
            throw new IllegalArgumentException("param id must not be blank");
        }
        enumValues = Set.copyOf(Objects.requireNonNull(enumValues, "enumValues"));
    }

    /** Validate {@code value} (a FieldMap carrier, possibly null); empty result means it passed. */
    public Optional<String> validate(final Object value) {
        if (value == null) {
            return required ? Optional.of("is required") : Optional.empty();
        }
        if (!matchesType(value)) {
            return Optional.of("must be of type " + type);
        }
        if (value instanceof final Double d && !Double.isFinite(d)) {
            return Optional.of("must be a finite number");
        }
        if (!enumValues.isEmpty() && !enumValues.contains(value)) {
            return Optional.of("must be one of " + enumValues);
        }
        if (minimum != null || maximum != null) {
            final BigDecimal numeric = toDecimal(value);
            if (minimum != null && numeric.compareTo(minimum) < 0) {
                return Optional.of("must be >= " + minimum);
            }
            if (maximum != null && numeric.compareTo(maximum) > 0) {
                return Optional.of("must be <= " + maximum);
            }
        }
        return Optional.empty();
    }

    private boolean matchesType(final Object value) {
        return switch (type) {
            case INT64, TIMESTAMP -> value instanceof Long;
            case FLOAT64 -> value instanceof Double;
            case DECIMAL -> value instanceof BigDecimal;
            case STRING, ENUM -> value instanceof String;
            case BOOL -> value instanceof Boolean;
            default -> false;
        };
    }

    private static BigDecimal toDecimal(final Object value) {
        return switch (value) {
            case Long l -> BigDecimal.valueOf(l);
            case Double d -> BigDecimal.valueOf(d);
            case BigDecimal bd -> bd;
            default -> throw new IllegalArgumentException("not a numeric value: " + value);
        };
    }
}
