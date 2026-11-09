package com.soliscode.webui.command;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldType;

/**
 * A precompiled, allocation-free validator for one command parameter (command-router.md §Validation):
 * carrier type, required-ness, allowed enum values, and numeric bounds. {@link #validate} checks a single
 * bound value (the {@code FieldMap} carrier) and returns an error message, or empty if it passes.
 *
 * <p>A {@code list} param (#67) sets {@code item} to the element validator (and {@code type} is null): the
 * value must be a {@code List} whose every element passes {@code item}, mirroring the client field contract.
 * A scalar's {@code item} is null; {@code minimum} and {@code maximum} are null when unbounded.
 */
public record ParamValidator(String id, @Nullable FieldType type, boolean required, Set<String> enumValues,
        @Nullable BigDecimal minimum, @Nullable BigDecimal maximum, @Nullable ParamValidator item) {

    public ParamValidator {
        Objects.requireNonNull(id, "id");
        if (item == null) {
            Objects.requireNonNull(type, "type"); // a scalar requires its carrier type; a list uses `item`
        } else if (type != null) {
            // Mutually exclusive shapes: a list is driven by `item` and `validate` ignores scalar fields —
            // reject a mixed instance so a caller can't build one whose scalar facets are silently dead.
            throw new IllegalArgumentException("a list param must not also declare a scalar type");
        }
        if (id.isBlank()) {
            throw new IllegalArgumentException("param id must not be blank");
        }
        enumValues = Set.copyOf(Objects.requireNonNull(enumValues, "enumValues"));
    }

    /** A scalar param (no list element validator). */
    public static ParamValidator scalar(final String scalarId, final FieldType scalarType,
            final boolean isRequired, final Set<String> enums, final @Nullable BigDecimal min,
            final @Nullable BigDecimal max) {
        return new ParamValidator(scalarId, scalarType, isRequired, enums, min, max, null);
    }

    /** A {@code list} param: the value is a homogeneous list validated element-by-element by {@code item}. */
    public static ParamValidator list(final String listId, final boolean isRequired,
            final ParamValidator element) {
        return new ParamValidator(listId, null, isRequired, Set.of(), null, null,
                Objects.requireNonNull(element, "element"));
    }

    /** Validate {@code value} (a FieldMap carrier, possibly null); empty result means it passed. */
    public Optional<String> validate(final @Nullable Object value) {
        final ParamValidator element = item;
        if (element != null) {
            return validateList(value, element);
        }
        if (value == null) {
            return required ? Optional.of("is required") : Optional.empty();
        }
        if (!matchesType(value, Objects.requireNonNull(type, "a scalar param has a type (the constructor)"))) {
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

    /** A `list` param (#67): a List whose every element passes {@code item}; a required list needs ≥1. */
    private Optional<String> validateList(final @Nullable Object value, final ParamValidator element) {
        if (value == null) {
            return required ? Optional.of("is required") : Optional.empty();
        }
        if (!(value instanceof final List<?> list)) {
            return Optional.of("must be a list");
        }
        if (required && list.isEmpty()) {
            return Optional.of("is required");
        }
        for (int i = 0; i < list.size(); i++) {
            final Optional<String> elementError = element.validate(list.get(i));
            if (elementError.isPresent()) {
                return Optional.of("item " + (i + 1) + " " + elementError.get());
            }
        }
        return Optional.empty();
    }

    private static boolean matchesType(final Object value, final FieldType type) {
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
