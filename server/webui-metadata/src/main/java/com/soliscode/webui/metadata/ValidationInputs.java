/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldType;

/**
 * What publish validation needs that the document alone cannot give it (ADR-0045 D6, #272).
 *
 * <p>Two things. The view types the deployment can render ({@link ViewTypeCatalog}, per boot, #273),
 * and the virtual tables' output schemas (per publish, #272). {@code webui-metadata} cannot compute them: they
 * come from compiling the pipelines, which {@code MetadataService} already does before it publishes
 * (and used to discard). Passing them in lets the ONE validator check a chart bound to a virtual table,
 * instead of skipping it or growing a second gate where the schemas happen to live.
 *
 * <p>{@link #SOURCE_ONLY} carries none, so virtual-table checks are skipped. It exists for tests that
 * validate a document directly; no main-source code may use it, because a production publish that
 * skipped those checks would be the fail-open this type exists to prevent
 * ({@code ValidationInputsUsageTest} scans for it).
 *
 * @param virtualSchemas virtual table id → its output {@code column → type} (doc 07 type names); a
 *                       virtual table absent from it is not column-checked
 * @param viewTypes      the core view types and every installed pack's
 */
public record ValidationInputs(Map<String, Map<String, String>> virtualSchemas, ViewTypeCatalog viewTypes) {

    /** No virtual schemas, no packs: virtual-table checks are skipped. Tests only (see the class comment). */
    public static final ValidationInputs SOURCE_ONLY = new ValidationInputs(Map.of(), ViewTypeCatalog.CORE);

    /**
     * Copies {@code virtualSchemas} into an unmodifiable map whose inner schemas are unmodifiable too.
     *
     * @param virtualSchemas virtual table id → its output {@code column → type}
     * @param viewTypes      the core view types and every installed pack's
     * @throws NullPointerException if {@code viewTypes}, {@code virtualSchemas} or one of its schemas is null
     */
    public ValidationInputs {
        Objects.requireNonNull(viewTypes, "viewTypes");
        final Map<String, Map<String, String>> copy = new LinkedHashMap<>();
        virtualSchemas.forEach((table, schema) ->
                copy.put(table, Collections.unmodifiableMap(new LinkedHashMap<>(schema))));
        virtualSchemas = Collections.unmodifiableMap(copy);
    }

    /**
     * The inputs for a production publish: the deployment's view types and every virtual table's schema.
     *
     * @param schemas   virtual table id → its compiled output schema, {@code column → field type}
     * @param viewTypes the core view types and every installed pack's
     * @return the inputs, with each field type named as its doc 07 column type ({@code BOOL} → {@code bool})
     */
    public static ValidationInputs of(final Map<String, Map<String, FieldType>> schemas,
            final ViewTypeCatalog viewTypes) {
        final Map<String, Map<String, String>> named = new LinkedHashMap<>();
        schemas.forEach((table, schema) -> {
            final Map<String, String> columns = new LinkedHashMap<>();
            schema.forEach((column, type) -> columns.put(column, typeName(type)));
            named.put(table, columns);
        });
        return new ValidationInputs(named, viewTypes);
    }

    /** A {@link FieldType} as its doc 07 column type name ({@code BOOL} → {@code bool}). */
    static String typeName(final FieldType type) {
        return type.name().toLowerCase(Locale.ROOT);
    }
}
