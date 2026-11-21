/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
 *
 * @param id the parameter id, as named in the command's metadata and in the submitted params
 * @param type the scalar carrier type, or null for a list param
 * @param required whether a value must be present (for a list, non-empty)
 * @param enumValues the allowed values; empty means any value of the type
 * @param minimum the inclusive lower bound, or null when unbounded below
 * @param maximum the inclusive upper bound, or null when unbounded above
 * @param item the element validator of a list param, or null for a scalar
 */
public record ParamValidator(String id, @Nullable FieldType type, boolean required, Set<String> enumValues,
        @Nullable BigDecimal minimum, @Nullable BigDecimal maximum, @Nullable ParamValidator item) {

    /**
     * Validates the shape (exactly one of {@code type} and {@code item}) and copies {@code enumValues}.
     *
     * @param id the parameter id
     * @param type the scalar carrier type, or null for a list
     * @param required whether a value must be present
     * @param enumValues the allowed values
     * @param minimum the inclusive lower bound, or null
     * @param maximum the inclusive upper bound, or null
     * @param item the list element validator, or null
     * @throws NullPointerException if {@code id} or {@code enumValues} is null, or both {@code type} and
     *     {@code item} are null
     * @throws IllegalArgumentException if {@code id} is blank, or both {@code type} and {@code item} are set
     */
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

    /**
     * A scalar param (no list element validator).
     *
     * @param scalarId the parameter id
     * @param scalarType the carrier type the value must have
     * @param isRequired whether a value must be present
     * @param enums the allowed values; empty means any value of the type
     * @param min the inclusive lower bound, or null when unbounded below
     * @param max the inclusive upper bound, or null when unbounded above
     * @return the scalar validator
     * @throws NullPointerException if {@code scalarId}, {@code scalarType} or {@code enums} is null
     * @throws IllegalArgumentException if {@code scalarId} is blank
     */
    public static ParamValidator scalar(final String scalarId, final FieldType scalarType,
            final boolean isRequired, final Set<String> enums, final @Nullable BigDecimal min,
            final @Nullable BigDecimal max) {
        return new ParamValidator(scalarId, scalarType, isRequired, enums, min, max, null);
    }

    /**
     * A {@code list} param: the value is a homogeneous list validated element-by-element by {@code item}.
     *
     * @param listId the parameter id
     * @param isRequired whether a non-empty list must be present
     * @param element the validator every element must pass
     * @return the list validator
     * @throws NullPointerException if {@code listId} or {@code element} is null
     * @throws IllegalArgumentException if {@code listId} is blank
     */
    public static ParamValidator list(final String listId, final boolean isRequired,
            final ParamValidator element) {
        return new ParamValidator(listId, null, isRequired, Set.of(), null, null,
                Objects.requireNonNull(element, "element"));
    }

    /**
     * Validate {@code value} (a FieldMap carrier, possibly null); empty result means it passed.
     *
     * @param value the bound value of this parameter, or null when absent
     * @return the first error found (e.g. {@code is required}, {@code must be >= 0}), or empty if the value
     *     passes
     */
    public Optional<String> validate(final @Nullable Object value) {
        return validate(value, required);
    }

    /**
     * Validate {@code value} with the requiredness a param rule decided (ADR-0055 D2) in place of the declared
     * one.
     *
     * @param value the bound value of this parameter, or null when absent
     * @param effectiveRequired whether a value must be present
     * @return the first error found, or empty if the value passes
     */
    public Optional<String> validate(final @Nullable Object value, final boolean effectiveRequired) {
        final ParamValidator element = item;
        if (element != null) {
            return validateList(value, element, effectiveRequired);
        }
        if (value == null) {
            return effectiveRequired ? Optional.of("is required") : Optional.empty();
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
        return checkBounds(value);
    }

    /** The min/max rule over a value of the param's type; empty when it is unbounded or within bounds. */
    private Optional<String> checkBounds(final Object value) {
        if (minimum == null && maximum == null) {
            return Optional.empty();
        }
        final BigDecimal numeric = toDecimal(value);
        if (minimum != null && numeric.compareTo(minimum) < 0) {
            return Optional.of("must be >= " + minimum);
        }
        if (maximum != null && numeric.compareTo(maximum) > 0) {
            return Optional.of("must be <= " + maximum);
        }
        return Optional.empty();
    }

    /** A `list` param (#67): a List whose every element passes {@code item}; a required list needs ≥1. */
    private Optional<String> validateList(final @Nullable Object value, final ParamValidator element,
            final boolean effectiveRequired) {
        if (value == null) {
            return effectiveRequired ? Optional.of("is required") : Optional.empty();
        }
        if (!(value instanceof final List<?> list)) {
            return Optional.of("must be a list");
        }
        if (effectiveRequired && list.isEmpty()) {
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

    /**
     * The shape gate (ADR-0055 D2): whether a PRESENT value has this param's carrier, a scalar of its type or a
     * flat list of its {@code items} type, before any rule reads it. Requiredness, enums, finiteness and bounds
     * are {@link #validate}'s.
     *
     * @param value the received value, never null
     * @return the carrier error, or empty when the shape is right
     */
    public Optional<String> carrierError(final Object value) {
        final ParamValidator element = item;
        if (element == null) {
            final FieldType scalar = Objects.requireNonNull(type, "a scalar param has a type (the constructor)");
            return matchesType(value, scalar) ? Optional.empty() : Optional.of("must be of type " + scalar);
        }
        if (!(value instanceof final List<?> list)) {
            return Optional.of("must be a list");
        }
        final FieldType itemType = Objects.requireNonNull(element.type, "a list's element is a scalar");
        for (int i = 0; i < list.size(); i++) {
            final Object e = list.get(i);
            if (e == null || !matchesType(e, itemType)) {
                return Optional.of("item " + (i + 1) + " must be of type " + itemType);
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
