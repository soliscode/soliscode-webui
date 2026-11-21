/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The metadataVersion 1.22 view rules (ADR-0045 D5–D7, #273): a pack view type's {@code bind} and
 * {@code config}, any view's {@code settingDefaults}, one default per panel, and app settings outside the
 * installed packs' namespaces. A declared core type (ADR-0052, #278) takes the pack-view rules from its
 * own {@code since}, and refuses {@code linking.emits}.
 *
 * <p>Its own class because {@code MetadataValidator} is at its file-length cap. Everything here reads the
 * deployment's {@link ViewTypeCatalog}: a rule about a pack's slots cannot be evaluated without the pack's
 * declaration, which is why the catalog is a validation input rather than something the document says.
 */
final class ViewBindings {

    private ViewBindings() {
    }

    /** Whether {@code type} is a type this deployment renders: core (declared or not), or an installed pack's. */
    static boolean known(final String type, final Set<String> coreTypes, final ViewTypeCatalog catalog) {
        return coreTypes.contains(type) || catalog.declaredType(type) != null;
    }

    /**
     * One view's 1.22 keys.
     *
     * @param columnsOf a table's columns as charts see them (source declared, virtual compiled), or null
     *                  when unknown
     * @param appSettings the document's {@code settings[]}, which declare the settings core views consume
     */
    static void checkView(final JsonNode view, final String base, final String version,
            final ViewTypeCatalog catalog, final Set<String> tableIds,
            final Function<String, @Nullable Map<String, String>> columnsOf, final JsonNode appSettings,
            final BiConsumer<String, String> err) {
        final String type = view.path("type").asText("");
        final PackDeclaration.@Nullable CoreViewType core = catalog.coreType(type);
        if (core != null && belowSince(version, core.since())) {
            // ONE error, and no other rule of this method (ADR-0052 D3): below its version the type does
            // not exist, so its slots and options mean nothing yet.
            err.accept(base + "/type", "view type '" + type + "' requires metadataVersion " + core.since() + "+");
            return;
        }
        // A pack type's declaration, or a declared core type's: both take the pack-view rules.
        final PackDeclaration.@Nullable ViewType pack = catalog.declaredType(type);
        final boolean v122 = !MetadataVersions.below(version, 1, 22);
        if (!v122) {
            if (pack != null) {
                err.accept(base + "/type", "pack view type '" + type + "' requires metadataVersion 1.22+");
            }
            for (final String key : new String[] {"bind", "settingDefaults"}) {
                if (view.has(key)) {
                    err.accept(base + "/" + key, "'" + key + "' requires metadataVersion 1.22+");
                }
            }
            return;
        }
        if (pack != null) {
            checkPackView(view, base, core == null ? "a pack view" : "a '" + type + "' view", pack, tableIds,
                    columnsOf, err);
        } else if (view.has("bind")) {
            err.accept(base + "/bind", "'bind' is for declared view types; this core view binds through its config");
        }
        if (core != null && view.path("linking").path("emits").isArray()
                && !view.path("linking").path("emits").isEmpty()) {
            // A declared core type reports no selection in this release (ADR-0052 D3): an emit rule would
            // publish clean and never fire.
            err.accept(base + "/linking/emits", "a '" + type + "' view reports no selection, so it cannot emit");
        }
        checkSettingDefaults(view, base, type, pack, catalog, appSettings, err);
    }

    private static void checkPackView(final JsonNode view, final String base, final String noun,
            final PackDeclaration.ViewType pack, final Set<String> tableIds,
            final Function<String, @Nullable Map<String, String>> columnsOf, final BiConsumer<String, String> err) {
        final String table = view.path("table").asText("");
        if (table.isEmpty()) {
            err.accept(base + "/table", noun + " requires a 'table'");
        } else if (!tableIds.contains(table)) {
            err.accept(base + "/table", "unknown table: " + table);
        }
        final JsonNode bind = view.path("bind");
        if (!bind.isMissingNode() && !bind.isObject()) {
            err.accept(base + "/bind", "'bind' must be an object of slot → column");
        }
        final @Nullable Map<String, String> columns = tableIds.contains(table) ? columnsOf.apply(table) : null;
        for (final Map.Entry<String, JsonNode> e : bind.properties()) {
            checkSlotBinding(e.getKey(), e.getValue(), base + "/bind/" + e.getKey(), pack, columns, err);
        }
        pack.slots().forEach((name, slot) -> {
            if (slot.required() && !bind.has(name)) {
                err.accept(base + "/bind", "required slot '" + name + "' is not bound");
            }
        });
        for (final JsonNode consume : view.path("linking").path("consumes")) {
            if ("highlight".equals(consume.path("reaction").asText(""))) {
                // The contract has no way to deliver an applied selection to a pack (D4): a highlight
                // consume would publish clean and do nothing (#273 review).
                err.accept(base + "/linking", noun + " cannot declare a 'highlight' consume");
            }
        }
        checkPackConfig(view.path("config"), base, pack, err);
    }

    /**
     * One {@code bind} entry: a slot of the pack, bound to a column id, whose declared type the slot
     * accepts — the column checks only when the table's schema is known ({@code columns} non-null).
     */
    private static void checkSlotBinding(final String name, final JsonNode value, final String path,
            final PackDeclaration.ViewType pack, final @Nullable Map<String, String> columns,
            final BiConsumer<String, String> err) {
        final PackDeclaration.Slot slot = pack.slots().get(name);
        if (slot == null) {
            err.accept(path, "'" + name + "' is not a slot of " + pack.name()
                    + " (slots: " + pack.slots().keySet() + ")");
            return;
        }
        if (!value.isTextual() || value.asText().isEmpty()) {
            err.accept(path, "a slot binding must be a column id");
            return;
        }
        final String column = value.asText();
        if (columns == null) {
            return; // a virtual table validated without its schema: not checkable here
        }
        final String colType = columns.get(column);
        if (colType == null) {
            err.accept(path, "unknown column: " + column);
        } else if (MetadataValidator.COLUMN_TYPES.contains(colType) && !slot.types().contains(colType)) {
            err.accept(path, "slot '" + name + "' accepts " + slot.types() + ", column '" + column
                    + "' is " + colType);
        }
    }

    /** A pack view's {@code config}: an object of the pack's declared options, each a value it accepts. */
    private static void checkPackConfig(final JsonNode config, final String base, final PackDeclaration.ViewType pack,
            final BiConsumer<String, String> err) {
        if (!config.isMissingNode() && !config.isObject()) {
            err.accept(base + "/config", "'config' must be an object of option → value");
        }
        for (final Map.Entry<String, JsonNode> e : config.properties()) {
            final JsonNode option = pack.options().get(e.getKey());
            if (option == null) {
                err.accept(base + "/config/" + e.getKey(), "'" + e.getKey() + "' is not an option of "
                        + pack.name() + " (options: " + pack.options().keySet() + ")");
            } else if (!SettingValues.matches(option, e.getValue())) {
                err.accept(base + "/config/" + e.getKey(), "option '" + e.getKey() + "' does not accept "
                        + clip(e.getValue()));
            }
        }
    }

    private static void checkSettingDefaults(final JsonNode view, final String base, final String type,
            final PackDeclaration.@Nullable ViewType pack, final ViewTypeCatalog catalog, final JsonNode appSettings,
            final BiConsumer<String, String> err) {
        final JsonNode defaults = view.path("settingDefaults");
        if (defaults.isMissingNode()) {
            return;
        }
        if (!defaults.isObject()) {
            err.accept(base + "/settingDefaults", "'settingDefaults' must be an object of setting id → value");
            return;
        }
        final List<String> consumed = pack != null ? List.copyOf(pack.settings().keySet())
                : catalog.coreConsumedSettings(type);
        for (final Map.Entry<String, JsonNode> e : defaults.properties()) {
            final String path = base + "/settingDefaults/" + e.getKey();
            if (!consumed.contains(e.getKey())) {
                err.accept(path, "a '" + type + "' view does not consume setting '" + e.getKey()
                        + "' (it consumes " + consumed + ")");
                continue;
            }
            final JsonNode declaration = pack != null ? pack.settings().get(e.getKey())
                    : appDeclaration(appSettings, e.getKey());
            if (declaration == null) {
                err.accept(path, "setting '" + e.getKey() + "' has no declaration; declare it in settings[]");
            } else if (!SettingValues.matches(declaration, e.getValue())) {
                err.accept(path, "setting '" + e.getKey() + "' does not accept " + clip(e.getValue()));
            }
        }
    }

    /**
     * One default per setting per panel (D7): the panel settings menu shows one value for the whole
     * panel, so two views disagreeing would leave it nothing true to show.
     */
    static void checkPanelDefaults(final JsonNode panel, final String base, final BiConsumer<String, String> err) {
        final Map<String, JsonNode> seen = new LinkedHashMap<>();
        forEachView(panel, view -> view.path("settingDefaults").properties().forEach(e -> {
            final JsonNode prior = seen.putIfAbsent(e.getKey(), e.getValue());
            if (prior != null && !SettingValues.strictEquals(prior, e.getValue())) {
                err.accept(base, "two views in this panel declare different settingDefaults for '"
                        + e.getKey() + "' (" + clip(prior) + ", " + clip(e.getValue()) + ")");
            }
        }));
    }

    /** An app setting may not be declared in an installed pack's namespace (D2). */
    static void checkAppSettingId(final String id, final String path, final ViewTypeCatalog catalog,
            final BiConsumer<String, String> err) {
        for (final String packId : catalog.packIds()) {
            if (id.startsWith(packId + ".")) {
                err.accept(path, "setting id '" + id + "' is in the namespace of the installed pack '" + packId
                        + "'");
            }
        }
    }

    private static @Nullable JsonNode appDeclaration(final JsonNode appSettings, final String id) {
        for (final JsonNode s : appSettings) {
            if (id.equals(s.path("id").asText(""))) {
                return s;
            }
        }
        return null;
    }

    private static void forEachView(final JsonNode node, final Consumer<JsonNode> action) {
        if (node.path("view").isObject()) {
            action.accept(node.path("view"));
        }
        final JsonNode layout = node.path("layout");
        final JsonNode container = layout.isObject() ? layout : node;
        for (final JsonNode child : container.path("children")) {
            forEachView(child, action);
        }
        if (layout.isObject() && layout.path("view").isObject()) {
            action.accept(layout.path("view"));
        }
    }

    /** Whether {@code version} is below a declared core type's {@code since} ({@code major.minor}, parse-checked). */
    private static boolean belowSince(final String version, final String since) {
        final int dot = since.indexOf('.');
        return MetadataVersions.below(version, Integer.parseInt(since.substring(0, dot)),
                Integer.parseInt(since.substring(dot + 1)));
    }

    private static String clip(final JsonNode value) {
        final String s = value.toString();
        return s.length() > 80 ? s.substring(0, 80) + "..." : s;
    }
}
