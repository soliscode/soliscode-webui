/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The view types a deployment can render (ADR-0045 D6, #273): the core types and every installed pack's.
 *
 * <p>Built once per boot from the pack declarations the server can see and carried into each publish
 * through {@link ValidationInputs}. The monolith builds it from the packs installed in
 * {@code webui.packs.dir} (ADR-0046 D5): no pack is on the classpath, and {@link #CORE} is a deployment
 * with none installed, the catalog a bundled document is validated against.
 */
public final class ViewTypeCatalog {

    /** The core types only: no packs installed. */
    public static final ViewTypeCatalog CORE = new ViewTypeCatalog(List.of());

    /**
     * The settings each core view type consumes: what a core view's {@code settingDefaults} may set, and
     * what the panel settings menu lists (ADR-0028). Pinned to the client's {@code CONSUMED_BY_VIEW_TYPE}
     * by {@code metadata/vectors/view-types/consumed-settings.json}.
     */
    static final Map<String, List<String>> CORE_CONSUMED_SETTINGS =
            Map.of("table", List.of("grid.flashDurationMs"), "chart", List.of(), "form", List.of(),
                    "record", List.of());

    private final Map<String, PackDeclaration> packs;
    private final Map<String, PackDeclaration.ViewType> packTypes;

    /**
     * A catalog of the core view types plus every type the given packs declare.
     *
     * @param declarations the installed packs' parsed declarations
     * @throws IllegalArgumentException when two declarations share a pack id
     */
    public ViewTypeCatalog(final List<PackDeclaration> declarations) {
        final Map<String, PackDeclaration> byId = new LinkedHashMap<>();
        final Map<String, PackDeclaration.ViewType> types = new LinkedHashMap<>();
        for (final PackDeclaration d : declarations) {
            if (byId.putIfAbsent(d.id(), d) != null) {
                throw new IllegalArgumentException("two panel packs declare the id '" + d.id() + "'");
            }
            types.putAll(d.viewTypes());
        }
        this.packs = Collections.unmodifiableMap(byId);
        this.packTypes = Collections.unmodifiableMap(types);
    }

    /**
     * A catalog from raw declarations, each named by where it came from. A declaration that does not
     * parse is a boot failure naming its origin and every problem with it.
     *
     * @param byOrigin each raw {@code pack.json}, keyed by where it came from (named in a failure)
     * @return the catalog of the core types plus every declared pack type
     * @throws IllegalArgumentException when a declaration is invalid, or two declarations share a pack id
     */
    public static ViewTypeCatalog fromDeclarations(final Map<String, JsonNode> byOrigin) {
        final List<PackDeclaration> parsed = new ArrayList<>();
        final List<String> problems = new ArrayList<>();
        byOrigin.forEach((origin, json) -> {
            final PackDeclaration.Parsed p = PackDeclaration.parse(json);
            final PackDeclaration declaration = p.declaration();
            if (declaration == null) {
                problems.add(origin + ": " + p.errors());
            } else {
                parsed.add(declaration);
            }
        });
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("invalid panel pack declaration(s): " + problems);
        }
        return new ViewTypeCatalog(parsed);
    }

    /**
     * The declaration of the view type {@code type} names: an installed pack's, or a declared core type's
     * (ADR-0052), or null for any other type (the four undeclared core types included).
     *
     * <p>Reads the declared core types per call, never in the constructor ({@link DeclaredCoreTypes}:
     * {@link #CORE} is built in this class's static initialiser).
     *
     * @param type a qualified pack type ({@code <pack id>.<name>}) or a core type
     * @return its declaration, or null
     */
    public PackDeclaration.@Nullable ViewType declaredType(final String type) {
        final PackDeclaration.ViewType pack = packTypes.get(type);
        if (pack != null) {
            return pack;
        }
        final PackDeclaration.CoreViewType core = DeclaredCoreTypes.get(type);
        return core == null ? null : core.viewType();
    }

    /**
     * The declared core type {@code type} names (ADR-0052), or null when it is not one.
     *
     * @param type a view type
     * @return its declaration and the metadataVersion that introduces it, or null
     */
    public PackDeclaration.@Nullable CoreViewType coreType(final String type) {
        return DeclaredCoreTypes.get(type);
    }

    /**
     * The installed declaration with this pack id, or null.
     *
     * @param id a pack id
     * @return that pack's declaration, or null when no installed pack has the id
     */
    public @Nullable PackDeclaration pack(final String id) {
        return packs.get(id);
    }

    /**
     * The installed pack ids (their setting namespaces).
     *
     * @return an unmodifiable view of the ids, in the order the declarations were given
     */
    public Set<String> packIds() {
        return packs.keySet();
    }

    /**
     * The settings a CORE view type consumes; empty for an unknown type.
     *
     * @param type a core view type name, e.g. {@code table}
     * @return the setting ids it consumes, an immutable list
     */
    public List<String> coreConsumedSettings(final String type) {
        return CORE_CONSUMED_SETTINGS.getOrDefault(type, List.of());
    }
}
