package com.soliscode.webui.metadata;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import com.soliscode.webui.common.field.FieldType;

/**
 * What publish validation needs that the document alone cannot give it (ADR-0045 D6, #272).
 *
 * <p>Today that is the virtual tables' output schemas. {@code webui-metadata} cannot compute them: they
 * come from compiling the pipelines, which {@code MetadataService} already does before it publishes
 * (and used to discard). Passing them in lets the ONE validator check a chart bound to a virtual table,
 * instead of skipping it or growing a second gate where the schemas happen to live.
 *
 * <p>{@link #SOURCE_ONLY} carries none, so virtual-table checks are skipped. It exists for tests that
 * validate a document directly; no main-source code may use it, because a production publish that
 * skipped those checks would be the fail-open this type exists to prevent
 * ({@code ValidationInputsUsageTest} scans for it).
 *
 * @param virtualSchemas  virtual table id → its output {@code column → type} (doc 07 type names)
 * @param virtualKnown    whether {@code virtualSchemas} is authoritative; false only for SOURCE_ONLY
 */
public record ValidationInputs(Map<String, Map<String, String>> virtualSchemas, boolean virtualKnown) {

    /** No virtual schemas: virtual-table checks are skipped. Tests only (see the class comment). */
    public static final ValidationInputs SOURCE_ONLY = new ValidationInputs(Map.of(), false);

    public ValidationInputs {
        final Map<String, Map<String, String>> copy = new LinkedHashMap<>();
        virtualSchemas.forEach((table, schema) ->
                copy.put(table, Collections.unmodifiableMap(new LinkedHashMap<>(schema))));
        virtualSchemas = Collections.unmodifiableMap(copy);
    }

    /** The inputs for a production publish: every compiled virtual table's output schema. */
    public static ValidationInputs ofVirtualSchemas(final Map<String, Map<String, FieldType>> schemas) {
        final Map<String, Map<String, String>> named = new LinkedHashMap<>();
        schemas.forEach((table, schema) -> {
            final Map<String, String> columns = new LinkedHashMap<>();
            schema.forEach((column, type) -> columns.put(column, typeName(type)));
            named.put(table, columns);
        });
        return new ValidationInputs(named, true);
    }

    /** A {@link FieldType} as its doc 07 column type name ({@code BOOL} → {@code bool}). */
    static String typeName(final FieldType type) {
        return type.name().toLowerCase(Locale.ROOT);
    }
}
