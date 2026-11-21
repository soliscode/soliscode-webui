/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Reconcile-side reader for a source table's {@code sourceOptions} — the per-table option map a plugin
 * reads (#217).
 *
 * <p>Two plugins already read it and already refuse without it: {@code KafkaConsumerPlugin} wants
 * {@code topic}, {@code SqlPlugin} wants {@code query}. Neither could ever be satisfied from metadata,
 * because the only producer passed {@code Map.of()} — so the SPI field existed, the plugins read it, and
 * {@code plugin-spi.md} documented it as coming "from metadata table definition" while nothing populated
 * it.
 *
 * <p><strong>Deliberately NOT version-gated, and deliberately not a second validator</strong> — the same
 * split, for the same reason, as {@link DeclaredFeed}: a document that reaches this class has already been
 * through {@code TableSourceOptions.check}, so re-applying the 1.18 fence here would mean a pre-1.18
 * document's options being refused by one tier and honoured by the other. Publish decides; reconcile
 * reads.
 *
 * <p>Returns a plain {@code Map<String,String>} rather than anything from the data-source SPI, because
 * {@code webui-metadata} does not depend on it and must not: the option map travels to a {@code TableSpec}
 * assembled one module up.
 */
public final class DeclaredSourceOptions {

    private DeclaredSourceOptions() {
    }

    /**
     * The declared options, or an empty map when the field is absent.
     *
     * <p>Values are read with {@code asText()} only after {@code check} has established they are JSON
     * strings — so unlike {@code dataSources[].config}, which coerces a number to its text and an object
     * to {@code ""}, nothing silently changes shape here. That divergence between two adjacent string maps
     * is documented in doc 07 rather than smoothed over.
     *
     * @param table one {@code tables[]} entry
     * @return an immutable map of option name to value; empty when the field is absent or not an object
     */
    public static Map<String, String> of(final JsonNode table) {
        final JsonNode options = table.path(TableSourceOptions.FIELD);
        if (!options.isObject()) {
            return Map.of();
        }
        final Map<String, String> read = new LinkedHashMap<>();
        options.fieldNames().forEachRemaining(name -> read.put(name, options.path(name).asText("")));
        return Map.copyOf(read);
    }
}
