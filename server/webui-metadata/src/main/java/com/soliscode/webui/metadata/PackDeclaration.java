/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A panel pack's declaration, {@code pack.json} (ADR-0045 D1/D3, #273): everything publish needs to
 * validate a view of one of its types, so the server never runs pack code.
 *
 * <p>The validity rule is ONE rule in two languages: this parser and the client's
 * ({@code @soliscode/panel-sdk}) both run {@code metadata/vectors/packs/declarations.json}. It is strict:
 * an unknown key is an error at every level, because a typo in a declaration would otherwise drop a slot
 * or an option silently, and the first symptom would be a panel that renders the wrong thing.
 *
 * @param id        the pack id; its view types are {@code <id>.<name>}, its settings {@code <id>.*}
 * @param version   the declaration's version (D10's skew check compares it)
 * @param contract  the panel contract major it is written against
 * @param viewTypes its view types, by qualified type ({@code finance.candlestick})
 */
public record PackDeclaration(String id, String version, int contract, Map<String, ViewType> viewTypes) {

    /** The panel contract levels this server can validate for (ADR-0048: feature levels of one generation). */
    public static final Set<Integer> SUPPORTED_CONTRACTS = Set.of(1, 2);
    /** The first contract whose view types may declare command intents (ADR-0048, #299). */
    public static final int COMMANDS_CONTRACT = 2;

    /** Pack ids and view-type names. */
    static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*");
    /** Slot and option ids, which pack code reads by name. */
    static final Pattern SLOT = Pattern.compile("[a-zA-Z][a-zA-Z0-9]*");
    /** Ids a pack may not take: the core view types (incl. withdrawn) and the reserved setting prefixes. */
    static final Set<String> RESERVED_IDS = reservedIds();
    static final Set<String> OPTION_TYPES = Set.of("string", "integer", "number", "boolean", "enum", "color");
    static final Set<String> SETTING_TYPES =
            Set.of("string", "integer", "number", "decimal", "boolean", "enum", "color", "duration");
    static final Set<String> SETTING_SCOPES = Set.of("global", "app", "panel", "view");
    static final Set<String> X_TYPES = Set.of("timestamp", "int64", "float64", "decimal");
    /** Intent param types (ADR-0048 D1). */
    static final Set<String> INTENT_PARAM_TYPES = Set.of("string", "decimal", "integer", "boolean");
    /** The client evaluator never reads these members (expr FORBIDDEN_KEYS), so no intent param may be one. */
    static final Set<String> UNREADABLE_PARAM_IDS = Set.of("constructor", "prototype");
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+");
    private static final Pattern SINCE = Pattern.compile("[0-9]+\\.[0-9]+");
    private static final int MAX_WINDOW = 10_000;
    private static final int MAX_INTENTS = 16;
    private static final int MAX_INTENT_PARAMS = 16;

    /**
     * One view type.
     *
     * @param name     the unqualified name
     * @param title    display title (the panel catalog)
     * @param data     which feed the shell builds
     * @param slots    slot name → what it accepts
     * @param options  option id → declaration (the raw node; {@link SettingValues} checks values)
     * @param settings setting id → declaration (the raw node)
     * @param commands intent id → its declaration (contract 2, ADR-0048); empty when it declares none
     */
    public record ViewType(String name, String title, Data data, Map<String, Slot> slots,
            Map<String, JsonNode> options, Map<String, JsonNode> settings, Map<String, Intent> commands) { }

    /**
     * A command intent a view type can send (ADR-0048 D1); the application maps it to one of its commands.
     *
     * @param id     the intent id
     * @param title  its display title (the shell's failure notification names it)
     * @param params param id → type, in declaration order; every param is required
     */
    public record Intent(String id, String title, Map<String, String> params) { }

    /**
     * A slot: the column types it accepts and whether a view must bind it.
     *
     * @param types    the doc 07 column types a column bound to it may have
     * @param required whether a view of this type must bind it; false when the declaration omits it
     */
    public record Slot(Set<String> types, boolean required) { }

    /**
     * The feed (D3). {@code rows}: {@code window} and an optional {@code sort} slot. {@code series}:
     * {@code x}, an optional {@code seriesKey}, {@code upsert} and {@code downsample}. A field the
     * other mode carries is null ({@code window}, an int, is 0), and so are {@code sortSlot}/{@code sortDir}
     * with no {@code sort} and {@code seriesKey} when none is declared.
     *
     * @param mode       {@code rows} or {@code series}
     * @param window     rows mode: the row cap, 1..10,000 (default 1,000)
     * @param sortSlot   rows mode: the slot the rows are sorted by
     * @param sortDir    rows mode: {@code asc} (the default when {@code sort} omits it) or {@code desc}
     * @param x          series mode: the slot that is the x axis
     * @param seriesKey  series mode: the slot whose value splits rows into series
     * @param upsert     series mode: {@code append} (the default) or {@code byX}, which replaces the point
     *                   at an existing x
     * @param downsample series mode: {@code lttb} or {@code none}; defaults to {@code none} for a {@code byX}
     *                   series, which cannot be downsampled, and to {@code lttb} otherwise
     */
    public record Data(String mode, int window, @Nullable String sortSlot, @Nullable String sortDir,
            @Nullable String x, @Nullable String seriesKey, @Nullable String upsert, @Nullable String downsample) { }

    /**
     * A parse: the declaration, or why not. Exactly one of the two is present: {@code declaration} is
     * null when {@code errors} is not empty.
     *
     * @param declaration the parsed declaration, or null when it is invalid
     * @param errors      every reason it is invalid; empty when it is valid
     */
    public record Parsed(@Nullable PackDeclaration declaration, List<MetadataError> errors) { }

    /**
     * A declared core view type (ADR-0052 D1): a view-type declaration with an unqualified name, and the
     * metadataVersion that introduces it.
     *
     * @param since    the metadataVersion ({@code major.minor}) from which publish accepts the type
     * @param viewType its declaration; its {@link ViewType#name()} is the type
     */
    public record CoreViewType(String since, ViewType viewType) { }

    /**
     * A parse of one declared core view type: the type, or why not (exactly one is present).
     *
     * @param coreType the parsed type, or null when it is invalid
     * @param errors   every reason it is invalid; empty when it is valid
     */
    record CoreParsed(@Nullable CoreViewType coreType, List<MetadataError> errors) { }

    /**
     * Parse and validate a declaration. Never throws on bad input.
     *
     * @param root the parsed {@code pack.json}; a non-object is reported as an error
     * @return the declaration, or every error found in it
     */
    public static Parsed parse(final JsonNode root) {
        final List<MetadataError> errors = new ArrayList<>();
        final BiConsumer<String, String> err = (path, message) -> errors.add(new MetadataError(path, message));
        if (root == null || !root.isObject()) {
            err.accept("/", "a pack declaration must be a JSON object");
            return new Parsed(null, errors);
        }
        onlyKeys(root, "", Set.of("id", "version", "contract", "viewTypes"), err);
        final String id = text(root, "id");
        final String version = text(root, "version");
        checkIdentity(id, version, err);
        final JsonNode contractNode = root.path("contract");
        final int contract = jsInteger(contractNode, 0, Integer.MAX_VALUE) ? (int) contractNode.asDouble() : -1;
        if (!SUPPORTED_CONTRACTS.contains(contract)) {
            err.accept("/contract", "unsupported panel contract: " + contractNode + " (supported: "
                    + SUPPORTED_CONTRACTS + ")");
        }
        final Map<String, ViewType> viewTypes = viewTypes(root.path("viewTypes"), id, contract, err);
        return errors.isEmpty()
                ? new Parsed(new PackDeclaration(id, version, contract, viewTypes), List.of())
                : new Parsed(null, List.copyOf(errors));
    }

    /** The pack's {@code id} (a name no core type or setting namespace holds) and its semver {@code version}. */
    private static void checkIdentity(final String id, final String version, final BiConsumer<String, String> err) {
        if (!NAME.matcher(id).matches()) {
            err.accept("/id", "pack id must match [a-z][a-z0-9-]*: '" + id + "'");
        } else if (RESERVED_IDS.contains(id)) {
            err.accept("/id", "pack id '" + id + "' is reserved (a core view type or a setting namespace)");
        }
        if (!VERSION.matcher(version).matches()) {
            err.accept("/version", "pack version must be MAJOR.MINOR.PATCH: '" + version + "'");
        }
    }

    /** The pack's {@code viewTypes}, keyed {@code <pack>.<name>}, the first of a duplicated name kept. */
    private static Map<String, ViewType> viewTypes(final JsonNode types, final String id, final int contract,
            final BiConsumer<String, String> err) {
        final Map<String, ViewType> viewTypes = new LinkedHashMap<>();
        if (!types.isArray() || types.isEmpty()) {
            err.accept("/viewTypes", "a pack declares at least one view type");
            return viewTypes;
        }
        final Set<String> names = new HashSet<>();
        for (int i = 0; i < types.size(); i++) {
            final ViewType vt = viewType(types.get(i), "/viewTypes/" + i, id, contract, names, err);
            if (vt != null) {
                viewTypes.putIfAbsent(id + "." + vt.name(), vt);
            }
        }
        return viewTypes;
    }

    /**
     * Parse one declared core view type, {@code { since, declaration }} (ADR-0052 D1): the pack view-type
     * rules with the name as the namespace, contract 1 (no {@code commands}) and no {@code settings}. The
     * framework's own declarations only (a pack never has one). Never throws on bad input.
     *
     * @param entry one entry of {@code core-view-types.json}
     * @return the type, or every error found in it
     */
    static CoreParsed parseCoreViewType(final JsonNode entry) {
        final List<MetadataError> errors = new ArrayList<>();
        final BiConsumer<String, String> err = (path, message) -> errors.add(new MetadataError(path, message));
        if (!entry.isObject()) {
            return new CoreParsed(null, List.of(new MetadataError("/", "a core view type must be an object")));
        }
        onlyKeys(entry, "", Set.of("since", "declaration"), err);
        final String since = text(entry, "since");
        if (!SINCE.matcher(since).matches()) {
            err.accept("/since", "since must be a metadataVersion MAJOR.MINOR: " + entry.path("since"));
        }
        final JsonNode node = entry.path("declaration");
        final JsonNode settings = node.path("settings");
        if (!settings.isMissingNode() && !(settings.isArray() && settings.isEmpty())) {
            err.accept("/declaration/settings", "a declared core view type declares no settings (ADR-0052 D1)");
        }
        final ViewType vt = viewType(node, "/declaration", text(node, "name"), 1, new HashSet<>(), err);
        return vt != null && errors.isEmpty()
                ? new CoreParsed(new CoreViewType(since, vt), List.of())
                : new CoreParsed(null, List.copyOf(errors));
    }

    /**
     * One view type, or null when it is not an object or its {@code data} is malformed (both reported).
     * A view type returned claims its name in {@code names}; one whose name is taken is reported as a
     * duplicate and returned, and the caller keeps the first.
     */
    private static @Nullable ViewType viewType(final JsonNode node, final String base, final String packId,
            final int contract, final Set<String> names, final BiConsumer<String, String> err) {
        if (!node.isObject()) {
            err.accept(base, "a view type must be an object");
            return null;
        }
        onlyKeys(node, base, Set.of("name", "title", "data", "slots", "options", "settings", "commands"), err);
        final String name = text(node, "name");
        if (!NAME.matcher(name).matches()) {
            err.accept(base + "/name", "view type name must match [a-z][a-z0-9-]*: '" + name + "'");
        }
        final String title = text(node, "title");
        if (title.isBlank()) {
            err.accept(base + "/title", "a view type needs a non-blank title");
        }
        final Map<String, Slot> slots = slots(node.path("slots"), base + "/slots", err);
        final Data data = data(node.path("data"), base + "/data", slots, err);
        final Map<String, JsonNode> options = declarations(node.path("options"), base + "/options", err,
                (decl, path) -> option(decl, path, err));
        final Map<String, JsonNode> settings = declarations(node.path("settings"), base + "/settings", err,
                (decl, path) -> setting(decl, path, packId, err));
        final Map<String, Intent> commands = intents(node.path("commands"), base + "/commands", contract, err);
        if (data == null) {
            // Reported; it claims no name, so it is no one's duplicate, as in panel-sdk's parser
            // (declaration.ts). Before #330 it claimed it, and a same-named view type got a duplicate error.
            return null;
        }
        if (!names.add(name)) {
            err.accept(base + "/name", "duplicate view type: " + name);
        }
        return new ViewType(name, title, data, slots, options, settings, commands);
    }

    private static Map<String, Intent> intents(final JsonNode node, final String base, final int contract,
            final BiConsumer<String, String> err) {
        final Map<String, Intent> out = new LinkedHashMap<>();
        if (node.isMissingNode()) {
            return out;
        }
        if (contract < COMMANDS_CONTRACT) {
            err.accept(base, "command intents need panel contract " + COMMANDS_CONTRACT);
        }
        if (!node.isArray()) {
            err.accept(base, "must be an array");
            return out;
        }
        if (node.size() > MAX_INTENTS) {
            err.accept(base, "at most " + MAX_INTENTS + " intents");
        }
        for (int i = 0; i < node.size(); i++) {
            final String path = base + "/" + i;
            final JsonNode raw = node.get(i);
            if (!raw.isObject()) {
                err.accept(path, "an intent must be an object");
                continue;
            }
            onlyKeys(raw, path, Set.of("id", "title", "params"), err);
            final String id = text(raw, "id");
            final String title = text(raw, "title");
            if (title.isBlank()) {
                err.accept(path + "/title", "an intent needs a non-blank title");
            }
            final Map<String, String> params = intentParams(raw.path("params"), path + "/params", err);
            if (!SLOT.matcher(id).matches()) {
                err.accept(path + "/id", "intent id must match [a-zA-Z][a-zA-Z0-9]*: '" + id + "'");
            } else if (out.putIfAbsent(id, new Intent(id, title, params)) != null) {
                err.accept(path + "/id", "duplicate intent: " + id);
            }
        }
        return out;
    }

    private static Map<String, String> intentParams(final JsonNode node, final String base,
            final BiConsumer<String, String> err) {
        final Map<String, String> out = new LinkedHashMap<>();
        if (!node.isArray()) {
            err.accept(base, "an intent declares its 'params' (an array)");
            return out;
        }
        if (node.size() > MAX_INTENT_PARAMS) {
            err.accept(base, "at most " + MAX_INTENT_PARAMS + " params");
        }
        for (int i = 0; i < node.size(); i++) {
            final String path = base + "/" + i;
            final JsonNode raw = node.get(i);
            if (!raw.isObject()) {
                err.accept(path, "a param must be an object");
                continue;
            }
            onlyKeys(raw, path, Set.of("id", "type"), err);
            final String id = text(raw, "id");
            final String type = text(raw, "type");
            if (!INTENT_PARAM_TYPES.contains(type)) {
                err.accept(path + "/type", "intent param type must be one of " + INTENT_PARAM_TYPES);
            }
            if (!SLOT.matcher(id).matches()) {
                err.accept(path + "/id", "param id must match [a-zA-Z][a-zA-Z0-9]*: '" + id + "'");
            } else if (UNREADABLE_PARAM_IDS.contains(id)) {
                err.accept(path + "/id", "param id '" + id + "' is reserved: an expression can never read it");
            } else if (out.putIfAbsent(id, type) != null) {
                err.accept(path + "/id", "duplicate param: " + id);
            }
        }
        return out;
    }

    private static Map<String, Slot> slots(final JsonNode node, final String base,
            final BiConsumer<String, String> err) {
        final Map<String, Slot> slots = new LinkedHashMap<>();
        if (!node.isObject() || node.isEmpty()) {
            err.accept(base, "a view type declares at least one slot");
            return slots;
        }
        for (final Map.Entry<String, JsonNode> e : node.properties()) {
            final String path = base + "/" + e.getKey();
            if (!SLOT.matcher(e.getKey()).matches()) {
                err.accept(path, "slot name must match [a-zA-Z][a-zA-Z0-9]*: '" + e.getKey() + "'");
            }
            final JsonNode slot = e.getValue();
            if (!slot.isObject()) {
                err.accept(path, "a slot must be an object");
                continue;
            }
            onlyKeys(slot, path, Set.of("types", "required"), err);
            final Set<String> types = new LinkedHashSet<>();
            final JsonNode list = slot.path("types");
            if (!list.isArray() || list.isEmpty()) {
                err.accept(path + "/types", "a slot accepts at least one column type");
            } else {
                for (final JsonNode t : list) {
                    if (!t.isTextual() || !MetadataValidator.COLUMN_TYPES.contains(t.asText())) {
                        err.accept(path + "/types", "unknown column type: " + t);
                    } else if (!types.add(t.asText())) {
                        err.accept(path + "/types", "duplicate column type: " + t.asText());
                    }
                }
            }
            final JsonNode required = slot.path("required");
            if (!required.isMissingNode() && !required.isBoolean()) {
                err.accept(path + "/required", "'required' must be a boolean");
            }
            slots.put(e.getKey(), new Slot(Set.copyOf(types), required.asBoolean(false)));
        }
        return slots;
    }

    /** The feed, or null when it is malformed past reading (reported). */
    private static @Nullable Data data(final JsonNode node, final String base, final Map<String, Slot> slots,
            final BiConsumer<String, String> err) {
        if (!node.isObject()) {
            err.accept(base, "a view type declares its 'data' feed");
            return null;
        }
        final String mode = text(node, "mode");
        if ("rows".equals(mode)) {
            return rowsData(node, base, slots, err);
        }
        if ("series".equals(mode)) {
            return seriesData(node, base, slots, err);
        }
        err.accept(base + "/mode", "data mode must be 'rows' or 'series': '" + mode + "'");
        return null;
    }

    /** A {@code rows} feed: an optional row {@code window} and an optional {@code sort} over a slot. */
    private static Data rowsData(final JsonNode node, final String base, final Map<String, Slot> slots,
            final BiConsumer<String, String> err) {
        onlyKeys(node, base, Set.of("mode", "window", "sort"), err);
        final JsonNode window = node.path("window");
        int rows = 1000;
        if (!window.isMissingNode()) {
            if (!jsInteger(window, 1, MAX_WINDOW)) {
                err.accept(base + "/window", "window must be an integer in 1.." + MAX_WINDOW);
            } else {
                rows = (int) window.asDouble();
            }
        }
        final JsonNode sort = node.path("sort");
        String sortSlot = null;
        String dir = null;
        if (!sort.isMissingNode()) {
            onlyKeys(sort, base + "/sort", Set.of("slot", "dir"), err);
            sortSlot = text(sort, "slot");
            dir = sort.path("dir").isMissingNode() ? "asc" : text(sort, "dir");
            if (!slots.containsKey(sortSlot)) {
                err.accept(base + "/sort/slot", "sort names no declared slot: '" + sortSlot + "'");
            }
            if (!"asc".equals(dir) && !"desc".equals(dir)) {
                err.accept(base + "/sort/dir", "sort dir must be 'asc' or 'desc'");
            }
        }
        return new Data("rows", rows, sortSlot, dir, null, null, null, null);
    }

    /** A {@code series} feed: an {@code x} slot, an optional {@code seriesKey}, and how points are kept. */
    private static Data seriesData(final JsonNode node, final String base, final Map<String, Slot> slots,
            final BiConsumer<String, String> err) {
        onlyKeys(node, base, Set.of("mode", "x", "seriesKey", "upsert", "downsample"), err);
        final String x = text(node, "x");
        final Slot xSlot = slots.get(x);
        if (xSlot == null) {
            err.accept(base + "/x", "x names no declared slot: '" + x + "'");
        } else if (!X_TYPES.containsAll(xSlot.types())) {
            err.accept(base + "/x", "the x slot may accept only " + X_TYPES + ", accepts " + xSlot.types());
        }
        final String seriesKey = seriesKey(node, base, slots, err);
        final String upsert = node.path("upsert").isMissingNode() ? "append" : text(node, "upsert");
        if (!"append".equals(upsert) && !"byX".equals(upsert)) {
            err.accept(base + "/upsert", "upsert must be 'append' or 'byX'");
        }
        final String fallback = "byX".equals(upsert) ? "none" : "lttb";
        final String downsample = node.path("downsample").isMissingNode() ? fallback : text(node, "downsample");
        if (!"lttb".equals(downsample) && !"none".equals(downsample)) {
            err.accept(base + "/downsample", "downsample must be 'lttb' or 'none'");
        } else if ("byX".equals(upsert) && "lttb".equals(downsample)) {
            err.accept(base + "/downsample", "an upsert 'byX' series cannot be downsampled (use 'none')");
        }
        return new Data("series", 0, null, null, x, seriesKey, upsert, downsample);
    }

    /** A series feed's optional {@code seriesKey}: a declared slot that does not accept bytes. */
    private static @Nullable String seriesKey(final JsonNode node, final String base, final Map<String, Slot> slots,
            final BiConsumer<String, String> err) {
        if (node.path("seriesKey").isMissingNode()) {
            return null;
        }
        final String seriesKey = text(node, "seriesKey");
        final Slot key = slots.get(seriesKey);
        if (key == null) {
            err.accept(base + "/seriesKey", "seriesKey names no declared slot: '" + seriesKey + "'");
        } else if (key.types().contains("bytes")) {
            err.accept(base + "/seriesKey", "the seriesKey slot may not accept bytes");
        }
        return seriesKey;
    }

    /** A list of {@code {id, ...}} declarations, as an id-keyed map; an absent list is empty. */
    private static Map<String, JsonNode> declarations(final JsonNode list, final String base,
            final BiConsumer<String, String> err, final BiConsumer<JsonNode, String> check) {
        final Map<String, JsonNode> out = new LinkedHashMap<>();
        if (list.isMissingNode()) {
            return out;
        }
        if (!list.isArray()) {
            err.accept(base, "must be an array");
            return out;
        }
        for (int i = 0; i < list.size(); i++) {
            final JsonNode decl = list.get(i);
            final String path = base + "/" + i;
            if (!decl.isObject()) {
                err.accept(path, "must be an object");
                continue;
            }
            check.accept(decl, path);
            final String id = text(decl, "id");
            if (out.putIfAbsent(id, decl) != null) {
                err.accept(path + "/id", "duplicate id: " + id);
            }
        }
        return out;
    }

    private static void option(final JsonNode decl, final String path, final BiConsumer<String, String> err) {
        onlyKeys(decl, path, Set.of("id", "type", "default", "minimum", "maximum", "values", "title"), err);
        if (!SLOT.matcher(text(decl, "id")).matches()) {
            err.accept(path + "/id", "option id must match [a-zA-Z][a-zA-Z0-9]*: '" + text(decl, "id") + "'");
        }
        typedValueRules(decl, path, OPTION_TYPES, err);
    }

    private static void setting(final JsonNode decl, final String path, final String packId,
            final BiConsumer<String, String> err) {
        onlyKeys(decl, path, Set.of("id", "type", "default", "minimum", "maximum", "values", "title", "scopes"),
                err);
        final String id = text(decl, "id");
        if (!id.startsWith(packId + ".") || id.length() == packId.length() + 1) {
            err.accept(path + "/id", "a pack setting id must be '" + packId + ".<name>': '" + id + "'");
        }
        typedValueRules(decl, path, SETTING_TYPES, err);
        final JsonNode scopes = decl.path("scopes");
        if (!scopes.isArray() || scopes.isEmpty()) {
            err.accept(path + "/scopes", "a setting needs at least one scope");
        } else {
            for (final JsonNode s : scopes) {
                if (!s.isTextual() || !SETTING_SCOPES.contains(s.asText())) {
                    err.accept(path + "/scopes", "unknown scope: " + s);
                }
            }
        }
    }

    /** The type, bounds, enum values and default rules shared by options and settings. */
    private static void typedValueRules(final JsonNode decl, final String path, final Set<String> allowed,
            final BiConsumer<String, String> err) {
        final String type = text(decl, "type");
        if (!allowed.contains(type)) {
            err.accept(path + "/type", "type must be one of " + new TreeSet<>(allowed) + ": '" + type
                    + "'");
            return;
        }
        for (final String bound : new String[] {"minimum", "maximum"}) {
            final JsonNode b = decl.path(bound);
            if (!b.isMissingNode() && !b.isNumber()) {
                err.accept(path + "/" + bound, bound + " must be a number");
            }
        }
        if (decl.path("minimum").isNumber() && decl.path("maximum").isNumber()
                && decl.path("minimum").asDouble() > decl.path("maximum").asDouble()) {
            err.accept(path, "minimum is greater than maximum");
        }
        if ("enum".equals(type) && (!decl.path("values").isArray() || decl.path("values").isEmpty())) {
            err.accept(path + "/values", "an enum needs a non-empty 'values'");
        }
        SettingValues.checkDefault(decl, path, err);
    }

    /**
     * JavaScript's {@code Number.isInteger} plus a range, decided on the DOUBLE value as the client's parser
     * decides it (#273 review): {@code 1.0} is the integer 1 (Jackson reads it as a DoubleNode), and a value
     * past an int's range is out of range, never truncated by {@code asInt()} into one that looks valid.
     */
    static boolean jsInteger(final JsonNode node, final double min, final double max) {
        if (!node.isNumber()) {
            return false;
        }
        final double d = node.asDouble();
        return !Double.isInfinite(d) && d == Math.rint(d) && d >= min && d <= max;
    }

    /**
     * Ids a pack may not take: the core view types (incl. withdrawn, and the declared ones), the reserved
     * setting prefixes, and the
     * namespaces of the settings core view types consume ({@code grid.*}): a pack owning one would make every
     * application that declares {@code grid.flashDurationMs} unpublishable (#273 review).
     */
    private static Set<String> reservedIds() {
        final Set<String> ids = new HashSet<>(Set.of("table", "chart", "form", "record", "custom",
                "editor", "chrome", "theme", "dialog", "sound"));
        ids.addAll(DeclaredCoreTypes.NAMES); // a literal: reading it parses nothing (ADR-0052 D3)
        ViewTypeCatalog.CORE_CONSUMED_SETTINGS.values().forEach(settings -> settings.forEach(
                id -> ids.add(id.substring(0, Math.max(0, id.indexOf('.'))))));
        ids.remove("");
        return Set.copyOf(ids);
    }

    private static void onlyKeys(final JsonNode node, final String base, final Set<String> allowed,
            final BiConsumer<String, String> err) {
        for (final Map.Entry<String, JsonNode> field : node.properties()) {
            final String key = field.getKey();
            if (!allowed.contains(key)) {
                err.accept(base + "/" + key, "unknown key '" + key + "'");
            }
        }
    }

    private static String text(final JsonNode node, final String key) {
        final JsonNode v = node.path(key);
        return v.isTextual() ? v.asText() : "";
    }
}
