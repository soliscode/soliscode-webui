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

    /** @throws IllegalArgumentException when two declarations share a pack id */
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

    /** The pack view type {@code type} names, or null when it is not an installed pack's. */
    public PackDeclaration.@Nullable ViewType packType(final String type) {
        return packTypes.get(type);
    }

    /** The installed declaration with this pack id, or null. */
    public @Nullable PackDeclaration pack(final String id) {
        return packs.get(id);
    }

    /** The installed pack ids (their setting namespaces). */
    public Set<String> packIds() {
        return packs.keySet();
    }

    /** The settings a CORE view type consumes; empty for an unknown type. */
    public List<String> coreConsumedSettings(final String type) {
        return CORE_CONSUMED_SETTINGS.getOrDefault(type, List.of());
    }
}
