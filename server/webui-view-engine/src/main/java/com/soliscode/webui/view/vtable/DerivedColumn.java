/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.Objects;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A column a {@link DeriveOperator} computes from a row: its output id and an expression evaluated
 * against the full row (doc 06 — derived columns via a safe expression language). The expression is
 * supplied compiled; the metadata→operator factory compiles it from the column's CEL {@code expr}. An
 * expression returning {@code null} (e.g. a referenced column is absent) omits the derived column for
 * that row.
 *
 * @param id         the output column id
 * @param expression the compiled expression: full row → carrier value (or {@code null} to omit)
 */
public record DerivedColumn(String id, Function<FieldMap, @Nullable Object> expression) {

    /**
     * Validates the components.
     *
     * @throws IllegalArgumentException if {@code id} is blank
     */
    public DerivedColumn {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(expression, "expression");
        if (id.isBlank()) {
            throw new IllegalArgumentException("derived column id must not be blank");
        }
    }
}
