/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The declared core view types (ADR-0052, #278): core types written on the public panel contract, each a
 * pack-style declaration with an unqualified name. Read from {@code core-view-types.json} beside this class,
 * which a test pins to {@code metadata/vectors/view-types/core-view-types.json}.
 *
 * <p>Initialisation order matters (ADR-0052 D3, fact 8). {@link #NAMES} is a literal, so
 * {@code PackDeclaration}'s static initialiser can read it without parsing anything. The declarations are
 * parsed in {@link Holder}, on the first {@link #get} call, which must never come from a constructor or a
 * static initialiser: {@code ViewTypeCatalog.CORE} is built in its class's static initialiser, before
 * {@code CORE_CONSUMED_SETTINGS}, and {@code PackDeclaration}'s initialiser reads that map, so parsing from
 * there would run the parser with its constant sets still unassigned. {@code DeclaredCoreTypesInitTest}
 * loads the classes in that order in a fresh, isolated class loader.
 */
final class DeclaredCoreTypes {

    /** The declared core type names: no pack may take one as its id (ADR-0052 D3). */
    static final Set<String> NAMES = Set.of("kpi", "markdown");

    private DeclaredCoreTypes() {
    }

    /**
     * The declared core type {@code type} names, or null when it is not one.
     *
     * @param type a view type
     * @return its declaration and {@code since}, or null
     */
    static PackDeclaration.@Nullable CoreViewType get(final String type) {
        return NAMES.contains(type) ? Holder.TYPES.get(type) : null;
    }

    /** Every declared core type, by name, in the resource's order. */
    static Map<String, PackDeclaration.CoreViewType> all() {
        return Holder.TYPES;
    }

    /** Parsed on first use (the initialisation-on-demand idiom): see the class comment for why. */
    private static final class Holder {
        static final Map<String, PackDeclaration.CoreViewType> TYPES = load();
    }

    private static Map<String, PackDeclaration.CoreViewType> load() {
        final JsonNode root;
        try (InputStream in = DeclaredCoreTypes.class.getResourceAsStream("core-view-types.json")) {
            if (in == null) {
                throw new IllegalStateException("core-view-types.json is missing from the classpath");
            }
            root = new ObjectMapper().readTree(in);
        } catch (final IOException e) {
            throw new UncheckedIOException("core-view-types.json does not parse", e);
        }
        final Map<String, PackDeclaration.CoreViewType> out = new LinkedHashMap<>();
        for (final JsonNode entry : root.path("viewTypes")) {
            final PackDeclaration.CoreParsed parsed = PackDeclaration.parseCoreViewType(entry);
            final PackDeclaration.CoreViewType type = parsed.coreType();
            if (type == null) {
                throw new IllegalStateException("an invalid declared core view type: " + parsed.errors());
            }
            out.put(type.viewType().name(), type);
        }
        if (!out.keySet().equals(NAMES)) {
            throw new IllegalStateException("declared core view types " + out.keySet() + " are not NAMES " + NAMES);
        }
        return Collections.unmodifiableMap(out);
    }
}
