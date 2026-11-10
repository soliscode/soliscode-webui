package com.soliscode.webui.metadata;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.ActionControls.Scope;

/**
 * Validates an Application Definition (doc 07) at publish time, returning every precise
 * {@link MetadataError} (empty ⇒ valid). It checks structure (required fields, id format, allowed
 * enums/types), references (a view's table, a table's source, pipeline inputs, menu views, …
 * resolve to a declared id), uniqueness of ids, and that the virtual-table dependency graph is
 * acyclic. Expression (CEL) type-checking against column types arrives with the virtual-table
 * engine (M4); this validates the references those expressions live among.
 */
public final class MetadataValidator {

    // Package-private (so it precedes the private fields) so AssetRef can hold a sounds event class to
    // the SAME grammar rather than restating it: an event class becomes a setting id (ADR-0027).
    static final Pattern ID = Pattern.compile("^[A-Za-z][A-Za-z0-9]*([._-][A-Za-z0-9]+)*$");
    static final Set<String> COLUMN_TYPES =
            Set.of("string", "decimal", "int64", "float64", "bool", "timestamp", "bytes", "enum");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // A view's content type. Multi-view panels are expressed by a panel's layout tree, so `composite`
    // is no longer a type; `editor` is reserved (Phase 2) but accepted by the schema.
    // No `custom` or `editor`: no client renders either, so publish must not accept them (ADR-0045 D2, #273).
    private static final Set<String> VIEW_TYPES = Set.of("table", "chart", "form", "record");
    // No `candlestick`: it moved to the finance pack (ADR-0045 D9, #274); ChartColumns names the new type.
    private static final Set<String> CHART_TYPES = Set.of("line", "area", "bar", "gauge", "pie");
    /** The x-axis kinds a cartesian chart may declare (features/charts.md T21, #137). */
    private static final Set<String> X_AXIS_TYPES = Set.of("time", "value", "category");
    /** Duration suffix → milliseconds, for comparing declared ranges by SPAN (T24). */
    private static final Map<Character, Long> RANGE_UNIT_MS =
            Map.of('s', 1_000L, 'm', 60_000L, 'h', 3_600_000L, 'd', 86_400_000L);
    /** A `time` axis range: a positive integer with a unit suffix (features/charts.md T22). */
    private static final Pattern RANGE_DURATION = Pattern.compile("^[1-9]\\d*[smhd]$");
    /** Column types a gauge may bind (features/charts/gauge.md T16). */
    private static final Set<String> NUMERIC_COLUMN_TYPES = Set.of("int64", "float64", "decimal");
    /** The aggregate functions doc 06 defines; the indexed three are fenced at metadataVersion 1.6. */
    private static final Set<String> AGGREGATE_FNS =
            Set.of("sum", "count", "avg", "last", "min", "max");
    private static final Set<String> INDEXED_AGGREGATE_FNS = Set.of("last", "min", "max");

    private static final Set<String> PIPELINE_OPS =
            Set.of("filter", "project", "derive", "join", "aggregate", "union");
    // Panel-linking consume reactions (ADR-0016); the picker joins are client-only (no SWP change).
    private static final Set<String> LINK_REACTIONS =
            Set.of("filter", "resubscribe", "highlight", "parameter");

    /**
     * The context-type namespace the FRAMEWORK owns (ADR-0032), mirroring {@code chrome.} for action ids.
     *
     * Enforced in {@code validateContextTypes} and NOWHERE else, which is sufficient FOR LINKING: the
     * linking-rule check already refuses any {@code emits}/{@code consumes} type that is neither
     * {@code fdc3.*} nor declared, so a type an app cannot declare is a type it cannot BIND A REACTION
     * TO. A second guard at those sites could not fail, which reads exactly like a guard that passes.
     *
     * Deliberately not universal: an {@code intent} action target's {@code context.type} is validated
     * only as a non-empty string, so an app may NAME a reserved type there. That is inert — #69's
     * resolver opens the handler panel and audits the type, and delivery of the context into the view
     * is explicitly deferred — so there is nothing for a reserved type to reach. If that delivery ever
     * lands, this reservation has to grow a second site; the claim is scoped here so the next reader
     * finds the gap rather than the reassurance.
     *
     * It must not be an {@code fdc3.} prefix: that check short-circuits before consulting the declared
     * set, so an {@code fdc3.}-prefixed framework type would bypass this entirely. And not
     * {@code org.soliscode.*}, which doc 07 advertises to apps as theirs.
     *
     * Ungated by {@code metadataVersion}: it adds no metadata surface and cannot break an existing
     * document, since binding a type required declaring it here first. ADR-0026 is the precedent for a
     * syntactic rule applied unconditionally.
     */
    private static final String RESERVED_CONTEXT_PREFIX = "chrome.";
    // Action target keys (ADR-0019, doc 07); a target declares EXACTLY ONE. `command`/`intent` are Phase B
    // (accepted here, dropped by a Phase-A client); `openPanel`/`builtin` are resolved now.
    private static final Set<String> ACTION_TARGET_KEYS = Set.of("command", "builtin", "openPanel", "intent");
    // The framework builtins an action may target (must match the client shell's dispatch + the
    // interpreter): notifications, settings, and add-panel (the catalog dialog, ADR-0022).
    private static final Set<String> SUPPORTED_BUILTINS = Set.of("notifications", "settings", "add-panel");
    // The metadataVersions this validator knows; an unknown one is rejected at publish (doc 07
    // §Versioning, ADR-0022 extending ADR-0015). Rules may be version-conditional (see schema11).
    private static final Set<String> KNOWN_METADATA_VERSIONS =
            Set.of("1.0", "1.1", "1.2", "1.3", "1.4", "1.5", "1.6", "1.7", "1.8", "1.9", "1.10",
                    "1.11", "1.12", "1.13", "1.14", "1.15", "1.16", "1.17", "1.18", "1.19", "1.20",
                    "1.21", "1.22", "1.23", "1.24", "1.25", "1.26", "1.27", "1.28", "1.29");

    /** Framework-pinnable ids (ADR-0023): the only non-app ids {@code chrome.topbar.pins} may reference. */
    private static final Set<String> FRAMEWORK_PINNABLE_IDS =
            Set.of("theme.color", "theme.density", "chrome.themes");

    /** The client interpreter's setting types (interpreter.ts SETTING_TYPES — MUST NOT drift): a
     *  settings[] entry with any other type is DROPPED client-side, so a pin to it is dead chrome. */
    private static final Set<String> CLIENT_SETTING_TYPES = Set.of(
            "string", "integer", "number", "decimal", "boolean", "enum", "color", "duration", "soundRef");

    /** The client interpreter's scope tokens (interpreter.ts SETTING_SCOPES). */
    private static final Set<String> CLIENT_SETTING_SCOPES = Set.of("global", "app", "panel", "view");
    // Menu item types allowed from metadataVersion 1.1 (ADR-0022): open-panel is removed, and the
    // allow-list makes an unknown type fail fast instead of passing silently. 1.0 documents keep the
    // 1.0 rules (open-panel legal, unknown types inert).
    private static final Set<String> MENU_ITEM_TYPES_1_1 = Set.of("builtin", "separator");
    // Dialog presentations in CANONICAL order (default resolution + fallbacks walk this order).
    private static final List<String> DIALOG_PRESENTATIONS =
            List.of("floating", "drawer-right", "drawer-left", "window");
    // The framework-fixed dialog table (ADR-0022): id → presentation ceiling. MUST stay in step with
    // the client interpreter's KNOWN_DIALOGS (interpreter.ts); pinned by metadata/vectors/dialogs/.
    private static final Map<String, List<String>> KNOWN_DIALOGS = Map.of(
            "dialog.sc-panel-catalog", List.of("floating", "drawer-right", "drawer-left"),
            "dialog.sc-settings", DIALOG_PRESENTATIONS,
            "dialog.sc-themes", DIALOG_PRESENTATIONS,
            // ADR-0029 §9: one dialog for every command parameter form. The CEILING is all four even
            // though the client does not host `window` for it yet — the ceiling is what a document may
            // legally narrow to, and host-gating is a client delivery concern, not a publish rule.
            // Validating against a client's hosting would reject a document that becomes correct the
            // day the host lands, and would make this table mean two different things.
            "dialog.sc-command-params", DIALOG_PRESENTATIONS);
    // Reserved setting-id namespaces (framework-emitted declarations); app settings[] may not declare
    // them — rejected at publish from metadataVersion 1.1 (client-side they are filtered regardless).
    private static final List<String> RESERVED_SETTING_PREFIXES =
            List.of("chrome.", "theme.", "dialog.", "sound.");
    // Reserved id namespace for the actions the framework lowers from `menus[]`; a metadata `name` may not use it.
    private static final String LEGACY_MENU_PREFIX = "legacy-menu:";
    // Per-container chrome label styles (ADR-0019).
    private static final Set<String> LABEL_STYLES = Set.of("icon", "text", "both");
    // The chrome containers the framework owns (must match the interpreter's fixed set). An unknown
    // container in a `chrome` block is ignored (forward-compatible), like other additive metadata.
    private static final Set<String> CHROME_CONTAINERS =
            Set.of("topbar", "menubar", "panel-header", "view-toolbar", "row");
    // Per-panel layout-tree pathology bounds (#73): well above any real UI (a panel nests a handful of
    // splits over a handful of views) and far below the depth/breadth that would stack-overflow or wedge
    // either the validator or the client interpreter/mount. A layout past either bound is rejected at
    // publish so a deeply-nested / massively-fanned tree can't reach the recursive client paths.
    private static final int MAX_LAYOUT_DEPTH = 32;
    private static final int MAX_LAYOUT_NODES = 256;
    // A split node's flex direction; anything else is a typo the client would silently coerce to 'column'.
    private static final Set<String> LAYOUT_DIRECTIONS = Set.of("row", "column");
    // `key` is reserved for the row's primary key in action expression contexts (ADR-0019): `row.key` /
    // `selection.rows[i].key` always resolve to the RecordKey (the primary key rendered as a string), so a
    // row field literally named `key` is shadowed. No table (source column or virtual-table output) may
    // declare it — kept a table-level invariant so `row.key` is unambiguous over any view at any scope.
    private static final String KEY_RESERVED =
            "a column may not be named 'key': reserved for the row's primary key in action expressions";
    // A `var(--sc-…)` reference inside a theme token value — matches the client resolver's regex exactly
    // (resolve.ts: no whitespace inside `var(...)`), so the two languages agree on what is a reference.
    private static final Pattern VAR_REF = Pattern.compile("var\\((--sc-[a-z0-9-]+)\\)");
    // The built-in raw merged token base per color mode (var() chains preserved) that an app theme's overlay
    // is resolved on top of, plus the pre-ADR-0020 token aliases the client applies at load. A checked-in
    // copy of the TS built-ins + alias map (client generates it), kept in sync by the theme package's
    // token-base-drift.test.ts, so the server normalizes + resolves an app theme exactly as the client does
    // (#88).
    private static final Map<String, Map<String, String>> TOKEN_BASE;
    private static final Map<String, String> TOKEN_ALIASES;

    static {
        try (InputStream in = MetadataValidator.class.getResourceAsStream("/theme/token-base-v1.json")) {
            if (in == null) {
                throw new IllegalStateException("missing bundled theme token base: /theme/token-base-v1.json");
            }
            final JsonNode doc = MAPPER.readTree(in);
            final Map<String, Map<String, String>> base = new HashMap<>();
            for (final String mode : List.of("light", "dark")) {
                base.put(mode, readStringMap(doc.path(mode)));
            }
            TOKEN_BASE = Map.copyOf(base);
            TOKEN_ALIASES = readStringMap(doc.path("aliases"));
        } catch (final IOException e) {
            throw new IllegalStateException("cannot read theme token base", e);
        }
    }

    /** Creates a validator; it holds no per-document state, so one instance can validate many documents. */
    public MetadataValidator() {
    }

    /**
     * {@link #validate(String, ValidationInputs)} with {@link ValidationInputs#SOURCE_ONLY}. Tests only.
     *
     * @param json the Application Definition document, as JSON text
     * @return every validation failure; empty when the document is valid
     */
    public List<MetadataError> validate(final String json) {
        return validate(json, ValidationInputs.SOURCE_ONLY);
    }

    /**
     * Validate a document against the rules of doc 07, cross-checked against what the deployment knows.
     *
     * @param json   the Application Definition document, as JSON text
     * @param inputs the deployment's view types and the virtual tables' output schemas (ADR-0045 D6)
     * @return every validation failure; empty when the document is valid. JSON that does not parse, or
     *     whose root is not an object, yields a single error at {@code /}
     */
    public List<MetadataError> validate(final String json, final ValidationInputs inputs) {
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (final JsonProcessingException e) {
            return List.of(new MetadataError("/", "not valid JSON: " + e.getOriginalMessage()));
        }
        if (root == null || !root.isObject()) {
            return List.of(new MetadataError("/", "root must be a JSON object"));
        }
        return new Context(root, inputs).validate();
    }

    /** Read an object node's string fields into an immutable `key → value` map. */
    private static Map<String, String> readStringMap(final JsonNode node) {
        final Map<String, String> map = new HashMap<>();
        for (final Map.Entry<String, JsonNode> field : node.properties()) {
            map.put(field.getKey(), field.getValue().asText(""));
        }
        return Map.copyOf(map);
    }

    /** Per-document validation state: collected ids (for reference + uniqueness checks) + errors. */
    private static final class Context {

        private final JsonNode root;
        private final List<MetadataError> errors = new ArrayList<>();
        private final Set<String> dataSourceIds = new HashSet<>();
        private final Set<String> tableIds = new HashSet<>();
        private final Set<String> panelIds = new HashSet<>();
        private final Set<String> commandIds = new HashSet<>();
        // Command param ids (commandId → params) for typing an action's `command`-target `bind` (ADR-0019 B5b).
        private final Map<String, Set<String>> commandParams = new HashMap<>();
        // Each command's params and which are required (ADR-0048 D2: a pack view's mapping binds every
        // required one). Built in the same first pass as commandParams.
        private final Map<String, CommandShape> commandShapes = new HashMap<>();
        // The `list`-typed param ids per command (commandId → list params), so `bulk: "array"` can require
        // the action to bind at least one list param to collect the selection into (#67 slice 3).
        private final Map<String, Set<String>> commandListParams = new HashMap<>();
        private final Set<String> allIds = new HashSet<>();
        private final Map<String, JsonNode> virtualTables = new LinkedHashMap<>();
        // Source-table columns (tableId → column id → declared type) for validating panel-linking
        // field maps and the gauge binding (#123 widened the id-set to id→type); and the app-declared
        // custom context types (FDC3 standard `fdc3.*` are always known). ADR-0016.
        private final Map<String, Map<String, String>> tableColumns = new HashMap<>();
        /** Param ids per source table (ADR-0035), for the view-side supply checks. */
        private final Map<String, List<TableParams.Declared>> tableParams = new HashMap<>();
        // Source-table declared key columns (tableId → key[]) for the gauge single-key rule (#123).
        private final Map<String, List<String>> tableKeys = new HashMap<>();
        private final Set<String> declaredContextTypes = new HashSet<>();
        // Intent names handled by SOME panel (FDC3 `listensFor`, ADR-0016 Phase 2, #69). Collected in the
        // first pass so an `intent` action target can be checked against a handler declared in a LATER panel.
        private final Set<String> handledIntents = new HashSet<>();

        // Whether 1.1+ rules apply (ADR-0022): true for every known version except 1.0, so a NEW schema
        // minor inherits the newest rules until it adds its own conditions.
        private boolean schema11;

        /** True for metadataVersion 1.2+ documents ({@code chrome.topbar.pins} + the action-type fence, ADR-0023). */
        private boolean schema12;

        /** True for metadataVersion 1.3+ documents (the gauge chart binding, features/charts/gauge.md T16, #123). */
        private boolean schema13;

        /** True for metadataVersion 1.4+ documents (the pie binding, features/charts/pie.md T18, #124). */
        private boolean schema14;
        private boolean schema15;
        private boolean schema16;
        private boolean schema17;
        private boolean schema18;
        /** True for metadataVersion 1.9+ (ADR-0029 §5/§6: the pin model and the required menu path). */
        private boolean schema19;
        /**
         * True for metadataVersion 1.10+ (#158: a row-inline action must declare an icon).
         *
         * The gate exists because a new REQUIREMENT is not additive: tightening it at 1.9 would change
         * what "valid at 1.9" means for documents already published against it.
         */
        private boolean schema110;
        /**
         * Menu placements, collected across the whole document and checked per RENDERED SURFACE once
         * it has been read (ADR-0029 §5). A collision or a non-flat row path most often involves two
         * different scopes, which a per-`actions[]` check cannot see.
         */
        private final ActionMenus.Surfaces menuSurfaces = new ActionMenus.Surfaces();

        private final ValidationInputs given;

        private Context(final JsonNode document, final ValidationInputs validationInputs) {
            this.root = document;
            this.given = validationInputs;
        }

        /**
         * The columns a CHART may bind on {@code table}: a source table's declared columns, else a
         * virtual table's compiled output schema when the inputs carry it (ADR-0045 D6, #272), else
         * null (unknown: skip). Deliberately chart-only: the other column rules keep reading
         * {@code tableColumns}, so passing virtual schemas tightens nothing but the charts.
         */
        private @Nullable Map<String, String> chartColumns(final String table) {
            final Map<String, String> source = tableColumns.get(table);
            return source != null ? source : given.virtualSchemas().get(table);
        }

        private List<MetadataError> validate() {
            requireString("/metadataVersion", root.path("metadataVersion"));
            final String version = root.path("metadataVersion").asText("");
            if (!version.isEmpty() && !KNOWN_METADATA_VERSIONS.contains(version)) {
                // Unknown schema version: reject at publish (doc 07 §Versioning; the CLIENT tolerates an
                // unknown minor, but the server never certifies a document it cannot fully validate).
                err("/metadataVersion", "unknown metadataVersion: " + version
                        + " (known: " + new TreeSet<>(KNOWN_METADATA_VERSIONS) + ")");
            }
            // Version-conditional rules apply only under a KNOWN non-1.0 version: a missing or unknown
            // version already errored above, and layering 1.1-specific errors onto it would misattribute
            // the failure to a version the document never declared.
            this.schema11 = KNOWN_METADATA_VERSIONS.contains(version) && !"1.0".equals(version);
            this.schema12 = this.schema11 && !"1.1".equals(version);
            this.schema13 = this.schema12 && !"1.2".equals(version);
            this.schema14 = this.schema13 && !"1.3".equals(version);
            this.schema15 = this.schema14 && !"1.4".equals(version);
            this.schema16 = this.schema15 && !"1.5".equals(version);
            this.schema17 = this.schema16 && !"1.6".equals(version);
            this.schema18 = this.schema17 && !"1.7".equals(version);
            this.schema19 = this.schema18 && !"1.8".equals(version);
            // NB the chain is by PREDECESSOR, not string order: "1.10" sorts before "1.9"
            // lexically, so anything comparing these as text is wrong.
            this.schema110 = this.schema19 && !"1.9".equals(version);
            validateApp();
            collectIds();
            validateDataSources();
            validateTables();
            validateContextTypes();
            validatePanels();
            validateCommands();
            validateMenus();
            validateActions();
            validateChrome();
            FirstRun.check(root, version, this::err); // 1.24: defaultWorkspace, chrome.eventLog (ADR-0049)
            UnlinkRules.check(root, version, this::err); // 1.25: a consume rule's onUnlink (ADR-0050)
            // Every surface is known only now: a menu holds its own scope's actions PLUS the inherited
            // ones that opted in, so the rules that are properties of a surface run last.
            menuSurfaces.check(this::err);
            validateDialogs();
            validateSettings();
            AssetRef.checkSounds(root.path("sounds"), this::err);
            validateThemes();
            detectVirtualTableCycles();
            return List.copyOf(errors);
        }

        private void validateApp() {
            final JsonNode app = root.path("app");
            if (!app.isObject()) {
                err("/app", "required object is missing");
                return;
            }
            requireId("/app/id", app.path("id"));
            requireString("/app/version", app.path("version"));
            requireRoles("/app", app);
        }

        /** First pass: register every entity id (uniqueness across the document, ref targets). */
        private void collectIds() {
            collect("dataSources", dataSourceIds);
            collect("tables", tableIds);
            collect("panels", panelIds);
            collect("commands", commandIds);
            collect("menus", new HashSet<>()); // menus get ids too (uniqueness), but aren't ref targets
            // Register every intent a panel declares it handles (FDC3 `listensFor`, #69) BEFORE any action
            // target is validated, so an intent action can reference a handler declared in a later panel.
            for (final JsonNode panel : root.path("panels")) {
                for (final JsonNode intent : panel.path("intents")) {
                    if (intent.isTextual() && !intent.asText().isBlank()) {
                        handledIntents.add(intent.asText());
                    }
                }
            }
            // Index each command's declared param ids (first pass), so a scoped action's `bind` can be typed
            // against them when the panels are validated (which runs before validateCommands).
            for (final JsonNode command : root.path("commands")) {
                final String id = command.path("id").asText("");
                if (id.isEmpty()) {
                    continue;
                }
                final Set<String> params = new HashSet<>();
                final Set<String> listParams = new HashSet<>();
                final Set<String> required = new HashSet<>();
                for (final JsonNode param : command.path("params")) {
                    final String paramId = param.path("id").asText("");
                    if (!paramId.isEmpty()) {
                        params.add(paramId);
                        // Strict, as the client (`=== true`) and the catalog read it: "true" is not true.
                        if (param.path("required").isBoolean() && param.path("required").booleanValue()) {
                            required.add(paramId);
                        }
                        if ("list".equals(param.path("type").asText(""))) {
                            listParams.add(paramId);
                        }
                    }
                }
                commandParams.put(id, params);
                commandListParams.put(id, listParams);
                commandShapes.put(id, new CommandShape(params, required));
            }
        }

        private void collect(final String section, final Set<String> into) {
            final JsonNode array = root.path(section);
            if (!array.isArray()) {
                return;
            }
            for (int i = 0; i < array.size(); i++) {
                final String id = array.get(i).path("id").asText("");
                if (id.isEmpty()) {
                    continue; // missing id reported by the per-section structural check
                }
                if (!allIds.add(id)) {
                    err("/" + section + "/" + i + "/id", "duplicate id: " + id);
                } else {
                    into.add(id);
                }
            }
        }

        private void validateDataSources() {
            forEach("dataSources", (i, node, base) -> {
                requireId(base + "/id", node.path("id"));
                requireString(base + "/plugin", node.path("plugin"));
            });
        }

        private void validateTables() {
            forEach("tables", (i, node, base) -> {
                requireId(base + "/id", node.path("id"));
                final String type = node.path("type").asText("");
                requireRoles(base, node);
                // key[] is DECLARED metadata on both table kinds (a virtual table declares its
                // output key), so the gauge single-key rule is checkable for every table — only
                // the column existence/type checks depend on a static schema (review of #123).
                final List<String> keyColumns = new ArrayList<>();
                node.path("key").forEach(k -> keyColumns.add(k.asText("")));
                tableKeys.put(node.path("id").asText(""), keyColumns);
                if ("source".equals(type)) {
                    validateSourceTable(node, base);
                } else if ("virtual".equals(type)) {
                    validateVirtualTable(node, base);
                } else {
                    err(base + "/type", "table type must be 'source' or 'virtual'");
                }
            });
        }

        private void validateSourceTable(final JsonNode node, final String base) {
            final String source = node.path("source").asText("");
            if (source.isEmpty()) {
                err(base + "/source", "source table requires a 'source'");
            } else if (!dataSourceIds.contains(source)) {
                err(base + "/source", "unknown data source: " + source);
            }
            final JsonNode columns = node.path("columns");
            if (!columns.isArray() || columns.isEmpty()) {
                err(base + "/columns", "source table requires a non-empty 'columns'");
                return;
            }
            final Map<String, String> colTypes = new LinkedHashMap<>();
            for (int j = 0; j < columns.size(); j++) {
                final JsonNode col = columns.get(j);
                requireId(base + "/columns/" + j + "/id", col.path("id"));
                final String ctype = col.path("type").asText("");
                if (!COLUMN_TYPES.contains(ctype)) {
                    err(base + "/columns/" + j + "/type", "unknown column type: " + ctype);
                }
                colTypes.put(col.path("id").asText(""), ctype);
            }
            // No source column may be named `key` (reserved — see KEY_RESERVED); a same-named primary-key
            // column is rejected too, since `row.key` is the RecordKey string, not the column's typed value.
            if (colTypes.containsKey("key")) {
                err(base + "/columns", KEY_RESERVED);
            }
            // Index the columns so panel-linking field maps + the gauge binding validate against the table.
            tableColumns.put(node.path("id").asText(""), colTypes);
            // Source params (ADR-0035): which data a subscription asks the source to produce. Checked
            // here because both halves of the scoped-table contract — a param is a column, and that
            // column is a KEY column — need the columns and the key this method has just read.
            final List<String> key = new ArrayList<>();
            node.path("key").forEach(k -> key.add(k.asText("")));
            TableFeed.check(node, base, root.path("metadataVersion").asText(""), this::err);
            TableSourceOptions.checkOnSource(node, base, root.path("metadataVersion").asText(""), this::err);
            final List<TableParams.Declared> params = TableParams.check(node, base, colTypes, key,
                    root.path("metadataVersion").asText(""), this::err);
            if (!params.isEmpty()) {
                tableParams.put(node.path("id").asText(""), params);
            }
        }

        /** Collect the app-declared custom context types (panel linking); each requires a `type`. */
        private void validateContextTypes() {
            final JsonNode array = root.path("contextTypes");
            if (array.isMissingNode() || array.isNull()) {
                return;
            }
            if (!array.isArray()) {
                err("/contextTypes", "contextTypes must be an array");
                return;
            }
            for (int i = 0; i < array.size(); i++) {
                final String type = array.get(i).path("type").asText("");
                if (type.isEmpty()) {
                    err("/contextTypes/" + i + "/type", "a context type requires a 'type'");
                } else if (type.startsWith(RESERVED_CONTEXT_PREFIX)) {
                    err("/contextTypes/" + i + "/type",
                            "context types starting with '" + RESERVED_CONTEXT_PREFIX
                                    + "' are reserved for the framework: " + type);
                } else {
                    declaredContextTypes.add(type);
                }
            }
        }

        /**
         * The publish-time half of the aggregate contract (#135): the {@code fn} allow-list, the 1.6
         * fence on the INDEXED functions, and the {@code by}-only-with-{@code last} shape. Column
         * existence and type are NOT checked here — they need the in-force stage schema, which only
         * the pipeline compiler has, so they stay at reconcile (metadata-service.md §Publish). This
         * layer owns everything decidable from the document alone, which also means an unknown
         * {@code fn} now fails at PUBLISH rather than at reconcile.
         */
        private void validateAggregateFns(final JsonNode op, final String base) {
            if (!"aggregate".equals(op.path("op").asText(""))) {
                return;
            }
            final JsonNode aggregates = op.path("aggregates");
            for (int i = 0; i < aggregates.size(); i++) {
                final JsonNode agg = aggregates.get(i);
                final String path = base + "/aggregates/" + i;
                final String fn = agg.path("fn").asText("");
                if (!AGGREGATE_FNS.contains(fn)) {
                    err(path + "/fn", "unknown aggregate fn: " + fn
                            + " (known: " + new TreeSet<>(AGGREGATE_FNS) + ")");
                    continue;
                }
                if (INDEXED_AGGREGATE_FNS.contains(fn) && !schema16) {
                    err(path + "/fn", "aggregate fn '" + fn + "' requires metadataVersion 1.6+");
                }
                final JsonNode by = agg.path("by");
                if (!by.isMissingNode() && !by.isNull() && !"last".equals(fn)) {
                    err(path + "/by", "'by' is accepted only with the 'last' aggregate, not '" + fn + "'");
                }
            }
        }

        private void validateVirtualTable(final JsonNode node, final String base) {
            final JsonNode pipeline = node.path("pipeline");
            if (!pipeline.isArray() || pipeline.isEmpty()) {
                err(base + "/pipeline", "virtual table requires a non-empty 'pipeline'");
                return;
            }
            virtualTables.put(node.path("id").asText(""), node);
            // A virtual table may declare params of its own (ADR-0035 §5) — and until it was
            // validated here, one published clean and served nothing: `params` was read for a source
            // table and silently ignored on a virtual one, so the VIEW-side rules below (a view over
            // a table with a required param must supply one) never learned the table had any. The
            // schema-dependent half of the contract belongs to reconcile; `null` says so.
            final List<String> virtualKey = new ArrayList<>();
            node.path("key").forEach(k -> virtualKey.add(k.asText("")));
            TableSourceOptions.refuseOnVirtual(node, base, root.path("metadataVersion").asText(""), this::err);
            final List<TableParams.Declared> params = TableParams.check(node, base, null, virtualKey,
                    root.path("metadataVersion").asText(""), this::err);
            if (!params.isEmpty()) {
                tableParams.put(node.path("id").asText(""), params);
            }
            for (int j = 0; j < pipeline.size(); j++) {
                final JsonNode op = pipeline.get(j);
                final String opName = op.path("op").asText("");
                if (!PIPELINE_OPS.contains(opName)) {
                    err(base + "/pipeline/" + j + "/op", "unknown pipeline op: " + opName);
                }
                final String opBase = base + "/pipeline/" + j;
                for (final Map.Entry<String, String> ref : pipelineRefs(op).entrySet()) {
                    if (!tableIds.contains(ref.getValue())) {
                        err(opBase + "/" + ref.getKey(), "unknown table: " + ref.getValue());
                    }
                }
                rejectKeyOutput(op, base + "/pipeline/" + j);
                validateAggregateFns(op, base + "/pipeline/" + j);
                VirtualStages.check(op, opName, opBase, j,
                        root.path("metadataVersion").asText(""), this::err);
            }
        }

        /**
         * Every table a pipeline op REFERENCES, as {@code relative json path → table id}. One place,
         * because it feeds two rules that must agree — the unknown-table check and cycle detection —
         * and they had already drifted: `union` names its inputs as an ARRAY (`inputs[]`) rather
         * than the scalar `input`/`right`, so neither rule saw them (#138). A typo'd member would
         * have published clean and failed at reconcile, and a cycle carried through `inputs[]` would
         * have escaped the cycle invariant entirely.
         *
         * <p>Only TEXTUAL entries count. `inputs` that is an object rather than an array is skipped
         * — its `size()` is a field count, so indexing it positionally yields null — and a numeric
         * or boolean entry is not a table id, so coercing it through {@code asText} would invent
         * one. Both are shape errors the surrounding op rules report; this method's job is refs.
         */
        private Map<String, String> pipelineRefs(final JsonNode op) {
            final Map<String, String> refs = new LinkedHashMap<>();
            for (final String refField : List.of("input", "right")) {
                final String ref = op.path(refField).asText("");
                if (!ref.isEmpty()) {
                    refs.put(refField, ref);
                }
            }
            final JsonNode inputs = op.path("inputs");
            if (inputs.isArray()) {
                for (int k = 0; k < inputs.size(); k++) {
                    final JsonNode entry = inputs.get(k);
                    if (entry.isTextual() && !entry.asText().isEmpty()) {
                        refs.put("inputs/" + k, entry.asText());
                    }
                }
            }
            return refs;
        }

        /**
         * Reject a virtual-table pipeline op that would emit a row field named `key` (reserved — see
         * {@link #KEY_RESERVED}). Only ops that DECLARE a new output id can introduce one: a derive column
         * id, a join `select` output key, or an aggregate output id. Pass-through ops (filter/project, and an
         * aggregate's `groupBy` keys) can't introduce `key`, because no upstream op is allowed to declare it.
         */
        private void rejectKeyOutput(final JsonNode op, final String opBase) {
            final JsonNode deriveColumns = op.path("columns");
            for (int k = 0; k < deriveColumns.size(); k++) {
                if ("key".equals(deriveColumns.get(k).path("id").asText(""))) {
                    err(opBase + "/columns/" + k + "/id", KEY_RESERVED);
                }
            }
            if (op.path("select").isObject() && op.path("select").has("key")) {
                err(opBase + "/select/key", KEY_RESERVED);
            }
            final JsonNode aggregates = op.path("aggregates");
            for (int k = 0; k < aggregates.size(); k++) {
                if ("key".equals(aggregates.get(k).path("id").asText(""))) {
                    err(opBase + "/aggregates/" + k + "/id", KEY_RESERVED);
                }
            }
        }

        private void validatePanels() {
            forEach("panels", (i, node, base) -> {
                requireId(base + "/id", node.path("id"));
                requireString(base + "/title", node.path("title"));
                // Optional catalog presentation (ADR-0022): icon is a registry token or a safe
                // {asset} ref (the action-icon shape); description is hover text.
                AssetRef.checkIcon(node.path("icon"), base + "/icon", this::err);
                final JsonNode description = node.path("description");
                if (!description.isMissingNode() && !description.isTextual()) {
                    err(base + "/description", "description must be a string");
                }
                requireRoles(base, node);
                // A panel declares EXACTLY ONE of `layout` (a split tree of views) or, as a shorthand
                // for the common single-view case, a bare `view`. View ids are unique within a panel
                // (defaulted to view0, view1, … in document order), mirroring the client interpreter,
                // so per-view workspace state keyed `<panelId>/<viewId>` never collides (doc 07).
                final Set<String> viewIds = new HashSet<>();
                // The panel id is threaded down so an action's Site can spell its scope-qualified pin
                // id (ADR-0029 §6). Parsing it back out of `base` would work today and break the first
                // time a path segment changes.
                final String panelId = node.path("id").asText("");
                final int[] nextLeaf = {0};
                final int[] nodeCount = {0}; // total layout nodes visited in this panel (depth + fanout cap)
                if (node.has("layout") && node.has("view")) {
                    err(base, "a panel declares exactly one of 'view' or 'layout', not both");
                } else if (node.has("layout")) {
                    validateLayout(node.path("layout"), base + "/layout", viewIds, nextLeaf, nodeCount, 1,
                            panelId);
                } else if (node.has("view")) {
                    validateView(node.path("view"), base + "/view", viewIds, nextLeaf, panelId);
                } else {
                    err(base, "a panel requires a 'view' or a 'layout'");
                }
                ViewBindings.checkPanelDefaults(node, base, this::err);
                // Panel-scope actions[] (ADR-0019 B5b): their own name namespace.
                validateActionList(node.path("actions"), base + "/actions", Scope.PANEL, panelId, null,
                        null);
                // Panel intent handlers (FDC3 `listensFor`, #69): each entry a non-empty string name.
                final JsonNode intents = node.path("intents");
                if (!intents.isMissingNode() && !intents.isNull()) {
                    if (!intents.isArray()) {
                        err(base + "/intents", "intents must be an array of intent names");
                    } else {
                        for (int k = 0; k < intents.size(); k++) {
                            final JsonNode entry = intents.get(k);
                            if (!entry.isTextual() || entry.asText().isBlank()) {
                                err(base + "/intents/" + k, "an intent name must be a non-empty string");
                            }
                        }
                    }
                }
            });
        }

        /**
         * A layout node is a split (a `children` array) or a leaf (a `view`). Recurses, bounded by
         * {@link #MAX_LAYOUT_DEPTH} / {@link #MAX_LAYOUT_NODES} (#73). Returns {@code false} once either
         * bound is blown: the caller must then STOP — this short-circuits the whole traversal (one error,
         * bounded work) so a massively-fanned or deeply-nested tree can't force the validator to walk it
         * all, and can never reach the client's unbounded interpret/mount recursion.
         */
        private boolean validateLayout(final JsonNode node, final String base, final Set<String> viewIds,
                final int[] nextLeaf, final int[] nodeCount, final int depth, final String panelId) {
            if (++nodeCount[0] > MAX_LAYOUT_NODES) {
                err(base, "layout has too many nodes (limit " + MAX_LAYOUT_NODES + ")");
                return false;
            }
            if (depth > MAX_LAYOUT_DEPTH) {
                err(base, "layout is nested too deeply (limit " + MAX_LAYOUT_DEPTH + ")");
                return false;
            }
            if (node.path("children").isArray()) {
                validateDirection(node, base);
                final JsonNode children = node.path("children");
                if (children.isEmpty()) {
                    err(base + "/children", "a split requires at least one child");
                }
                for (int j = 0; j < children.size(); j++) {
                    final JsonNode child = children.get(j);
                    validateSize(child, base + "/children/" + j);
                    if (!validateLayout(child, base + "/children/" + j, viewIds, nextLeaf, nodeCount,
                            depth + 1, panelId)) {
                        return false; // budget blown downstream — abort the whole traversal
                    }
                }
            } else if (node.has("view")) {
                validateView(node.path("view"), base + "/view", viewIds, nextLeaf, panelId);
            } else {
                err(base, "a layout node requires 'children' (a split) or a 'view' (a leaf)");
            }
            return true;
        }

        /** A split's `direction`, when present with a non-null value, must be exactly `row` or `column`
         *  (else the client would silently coerce a typo to `column`). Absent OR null is fine — both mean
         *  "default", which the client renders as `column`; only a meaningful-but-wrong value is rejected,
         *  matching how {@link #optionalViewId} treats a null id as omitted. */
        private void validateDirection(final JsonNode split, final String base) {
            final JsonNode direction = split.path("direction");
            if (direction.isMissingNode() || direction.isNull()) {
                return;
            }
            if (!LAYOUT_DIRECTIONS.contains(direction.asText(""))) {
                err(base + "/direction", "split direction must be 'row' or 'column'");
            }
        }

        /** A child's `size` (its flex weight), when present with a non-null value, must be a positive
         *  finite number — the client emits it straight into CSS flex, and defaults a non-number to 1, so
         *  0/negative/string slips through as a collapsed or broken pane. Absent OR null is fine — both
         *  mean "default" (the client uses 1). Validated only at child positions, since the renderer reads
         *  `size` only there. */
        private void validateSize(final JsonNode child, final String base) {
            final JsonNode size = child.path("size");
            if (size.isMissingNode() || size.isNull()) {
                return;
            }
            if (!size.isNumber() || !Double.isFinite(size.asDouble()) || size.asDouble() <= 0) {
                err(base + "/size", "child size must be a positive number");
            }
        }

        /** A view (a content widget): a known type, a valid table (table views) + command (form views). */
        private void validateView(final JsonNode view, final String base, final Set<String> viewIds,
                final int[] nextLeaf, final String panelId) {
            final String explicitId = optionalViewId(view, base);
            final String viewId = explicitId.isEmpty() ? "view" + nextLeaf[0]++ : explicitId;
            if (!viewIds.add(viewId)) {
                err(base, "duplicate view id within panel: " + viewId);
            }
            menuSurfaces.view(panelId == null ? "" : panelId, viewId);
            validateViewTitle(view, base);
            validateViewContent(view, base);
            // View-scope actions[] and a table view's row-scope config.rowActions[] (ADR-0019 B5b): each is
            // its own name namespace.
            // An EXPLICIT id only: a defaulted `view0` is the validator's invention, not the author's,
            // so an action beneath it has no id it could be pinned by (ADR-0029 §6, slice 5's lesson).
            final @Nullable String pinnableViewId = explicitId.isEmpty() ? null : explicitId;
            validateActionList(view.path("actions"), base + "/actions", Scope.VIEW, panelId,
                    pinnableViewId, viewId);
            validateActionList(view.path("config").path("rowActions"), base + "/config/rowActions",
                    Scope.ROW, panelId, pinnableViewId, viewId);
        }

        /**
         * A leaf view's OPTIONAL {@code title} (#131): the region caption in a multi-view panel
         * (layout-and-windowing.md T15–T19). Absent or null means UNDECLARED (that region is simply
         * uncaptioned); anything else must be a non-blank string — the same predicate panel and
         * command titles carry, applied only when the field is present. An un-gated tightening
         * (#72/#73 precedent): a document carrying a blank or non-string leaf title validates
         * today and must be corrected before its next publish.
         *
         * <p>The client is lenient per ADR-0015 — it parses a blank/non-string title as undeclared
         * and renders no caption rather than an empty band. {@code metadata/vectors/panels/} pins
         * that accept/reject pair.
         */
        private void validateViewTitle(final JsonNode view, final String base) {
            final JsonNode title = view.path("title");
            if (title.isMissingNode() || title.isNull()) {
                return;
            }
            if (!title.isTextual() || title.asText().isBlank()) {
                err(base + "/title", "a view title, when present, must be a non-empty string");
            }
        }

        /**
         * A view's OPTIONAL id (#72). Returns the explicit id when it is a valid non-empty string, or
         * {@code ""} to signal "use the positional default" (the empty case the caller keys off).
         *
         * <p>Mirrors the client (`str(v['id']) || viewN`), which honours ONLY a non-empty string and
         * defaults everything else — but where the client silently DEFAULTS a non-string id (so `id: 123`
         * quietly becomes `view0` and can collide with another view), the server REJECTS it at publish.
         * Non-string and empty recover to the positional default (the cases the client also defaults, so
         * the positional numbering stays aligned and the uniqueness pass still catches any collision); an
         * invalid-but-string id keeps the string as the uniqueness key so a bad id doesn't spawn a noisy
         * secondary "duplicate view0" error for a value the client would actually use as-is.
         */
        private String optionalViewId(final JsonNode view, final String base) {
            final JsonNode idNode = view.path("id");
            if (idNode.isMissingNode() || idNode.isNull()) {
                return ""; // omitted → positional default
            }
            if (!idNode.isTextual()) {
                err(base + "/id", "view id must be a string");
                return ""; // the client coerces a non-string to '' and defaults it — recover the same way
            }
            final String id = idNode.asText();
            if (id.isEmpty()) {
                return ""; // explicit "" is treated as omitted, like the client
            }
            if (id.length() > MetadataIds.MAX_LENGTH) {
                err(base + "/id", "view id exceeds " + MetadataIds.MAX_LENGTH + " characters");
            } else if (!ID.matcher(id).matches()) {
                err(base + "/id", "view id is not a valid namespaced identifier: " + id);
            }
            return id; // keep the (possibly invalid) string as the uniqueness key — the client uses it as-is
        }

        /** The content checks shared by every view, independent of its id within the panel. */
        private void validateViewContent(final JsonNode view, final String base) {
            final String type = view.path("type").asText("");
            if (!ViewBindings.known(type, VIEW_TYPES, given.viewTypes())) {
                err(base + "/type", "unknown view type: " + type);
            }
            if ("table".equals(type)) {
                final String table = view.path("table").asText("");
                if (table.isEmpty()) {
                    err(base + "/table", "a table view requires a 'table'");
                } else if (!tableIds.contains(table)) {
                    err(base + "/table", "unknown table: " + table);
                }
            }
            if ("chart".equals(type)) {
                validateChart(view, base);
            }
            ViewParams.check(view, base, type, tableIds, tableColumns, tableKeys,
                    root.path("metadataVersion").asText(""), this::err);
            // The view side of a table's SOURCE params (ADR-0035 §7) — the rules that read what
            // `tableParams` has been collecting since slice 1 and nothing has read since.
            ViewParams.checkSourceParams(view, base,
                    tableParams.getOrDefault(view.path("table").asText(""), List.of()),
                    root.path("metadataVersion").asText(""), this::err);
            HierarchyViews.check(view, base, // 1.27: no scope (#324); 1.28: parentKey is a column (#325)
                    tableParams.getOrDefault(view.path("table").asText(""), List.of()),
                    tableColumns.get(view.path("table").asText("")),
                    root.path("metadataVersion").asText(""), this::err);
            ColumnFormats.check(view, base, tableColumns, root.path("metadataVersion").asText(""), this::err);
            // `searchable` is only meaningful on a text column, and since #223 it also decides whether
            // the Search control is offered — so the mistake is refused rather than absorbed (1.19).
            SearchableColumns.check(view, base, tableColumns,
                    root.path("metadataVersion").asText(""), this::err);
            // A view whose columns are ALL `hidden` would render no header — and the column chooser is
            // reached from one, so there would be no way back (1.20).
            HiddenColumns.check(view, base, tableColumns,
                    root.path("metadataVersion").asText(""), this::err);
            // Only a FORM names a command (#290), at the view top level or in its config, read as the client
            // does. Any other type's `config.command` is its own (a pack option may be named `command`).
            final String command = "form".equals(type) ? ViewCommand.read(view, base, this::err) : "";
            if (!command.isEmpty() && !commandIds.contains(command)) {
                err(base + "/command", "unknown command: " + command);
            } else if (command.isEmpty() && "form".equals(type)) {
                // A form with no command renders only a placeholder, so it must not publish (#287; the
                // ADR-0045 D2 rule). Un-gated: no known document declares one.
                err(base + "/command", "a form view requires a 'command'");
            }
            validateLinking(view, base);
            ViewBindings.checkView(view, base, root.path("metadataVersion").asText(""), given.viewTypes(), tableIds,
                    this::chartColumns, root.path("settings"), this::err);
            ViewCommandMappings.check(view, base, root.path("metadataVersion").asText(""),
                    given.viewTypes().packType(type), type.indexOf('.') > 0, commandShapes, this::err);
        }

        /**
         * Validate a view's panel-linking block (ADR-0016): each emit/consume rule needs a known context
         * type (FDC3 `fdc3.*` or declared in `contextTypes[]`); consumes need a known `reaction`; and the
         * mapped column (emit: the field VALUE; consume: the field KEY) must exist on the bound source
         * table (virtual/unknown tables have no static schema — column checks are skipped, as elsewhere).
         */
        private void validateLinking(final JsonNode view, final String base) {
            final JsonNode linking = view.path("linking");
            if (linking.isMissingNode() || linking.isNull()) {
                return;
            }
            if (!linking.isObject()) {
                err(base + "/linking", "linking must be an object");
                return;
            }
            final String table = view.path("table").asText("");
            // table/chart views already report an unknown table; flag it here for any OTHER view type
            // that declares linking against a missing table (its field maps would otherwise go unchecked).
            final String type = view.path("type").asText("");
            if (!table.isEmpty() && !tableIds.contains(table)
                    && !"table".equals(type) && !"chart".equals(type)) {
                err(base + "/linking", "linking references unknown table: " + table);
            }
            validateLinkRules(linking.path("emits"), table, base + "/linking/emits", true, view);
            validateLinkRules(linking.path("consumes"), table, base + "/linking/consumes", false, view);
        }

        private void validateLinkRules(final JsonNode rules, final String table, final String base,
                final boolean isEmit, final JsonNode view) {
            LinkRules.check(rules, table, base, isEmit, view, declaredContextTypes,
                    tableColumns.get(table), LINK_REACTIONS, this::err);
        }

        /**
         * titlePosition (features/charts/gauge.md T19, #132, metadataVersion 1.5+): where a view type
         * that DRAWS the region's name itself puts it. Top-level beside {@link #validateLegendPosition}
         * — presentation, not a per-type binding, so the next self-labelling type reuses it. Declaring
         * it where nothing draws a name is legal but inert (the mirror of legendPosition, which gauge
         * and pie validate but ignore).
         */
        private void validateTitlePosition(final JsonNode config, final String base) {
            final JsonNode titlePosition = config.path("titlePosition");
            if (titlePosition.isMissingNode() || titlePosition.isNull()) {
                return;
            }
            if (!schema15) {
                err(base + "/config/titlePosition", "titlePosition requires metadataVersion 1.5+");
                return;
            }
            if (!"top".equals(titlePosition.asText()) && !"bottom".equals(titlePosition.asText())) {
                err(base + "/config/titlePosition",
                        "titlePosition must be 'top' or 'bottom': " + titlePosition.asText());
            }
        }

        /**
         * The x-axis kind + trailing range (features/charts.md T21/T22, #137, metadataVersion 1.7).
         *
         * <p>"Range" means a different thing per axis kind, so the grammar is type-aware: a DURATION
         * for {@code time} ({@code 30s}/{@code 5m}/{@code 1h}/{@code 1d}), a positive NUMBER for
         * {@code value}. A {@code category} axis takes none at all — its x values never reach a
         * client series buffer (the data plane coerces x to a number), so a span would clip against
         * numbers that do not exist, and accepting the declaration would let an author ship
         * something that silently does nothing.
         *
         * <p>The unknown-kind case is an ERROR here while the client leniently falls back to
         * {@code time} — the recorded ADR-0015 asymmetry (strict at publish, tolerant at render),
         * pinned by the charts drift vectors.
         */
        private void validateXAxisRange(final JsonNode xAxis, final String base) {
            final JsonNode typeNode = xAxis.path("type");
            final String type = typeNode.isMissingNode() || typeNode.isNull()
                    ? "time" : typeNode.asText("");
            if (!X_AXIS_TYPES.contains(type)) {
                err(base + "/type", "unknown x-axis type: " + type
                        + " (known: " + new TreeSet<>(X_AXIS_TYPES) + ")");
                return;
            }
            validateRangeList(xAxis, base, type);
            final JsonNode range = xAxis.path("range");
            if (range.isMissingNode() || range.isNull()) {
                return;
            }
            if (!schema17) {
                err(base + "/range", "xAxis.range requires metadataVersion 1.7+");
                return;
            }
            if ("category".equals(type)) {
                err(base + "/range", "xAxis.range is not supported on a 'category' axis");
                return;
            }
            // Through the SAME parse the list uses (rather than a second copy of the grammar): the
            // two drifted the first time they were written separately — the single range accepted an
            // absurd duration the list rejected as non-finite.
            rangeSpan(range, type, base + "/range");
        }

        /**
         * The selectable range list (features/charts.md T24, #137, metadataVersion 1.8). Same
         * per-kind grammar as {@code range}, and three rules the control depends on:
         *
         * <ul>
         * <li>no DUPLICATE spans — the control carries a resolved span, so {@code ["60s", "1m"]}
         * cannot round-trip through one; collapsing them silently would drop an entry the author
         * wrote, so it is an error;</li>
         * <li>a declared {@code range} must be a MEMBER of the list, or the control opens unable to
         * represent the state the chart is in;</li>
         * <li>a non-empty array — an empty one declares a control with nothing to choose.</li>
         * </ul>
         */
        private void validateRangeList(final JsonNode xAxis, final String base, final String type) {
            final JsonNode ranges = xAxis.path("ranges");
            if (ranges.isMissingNode() || ranges.isNull()) {
                return;
            }
            if (!schema18) {
                err(base + "/ranges", "xAxis.ranges requires metadataVersion 1.8+");
                return;
            }
            if (!ranges.isArray() || ranges.isEmpty()) {
                err(base + "/ranges", "xAxis.ranges must be a non-empty array");
                return;
            }
            if ("category".equals(type)) {
                err(base + "/ranges", "xAxis.ranges is not supported on a 'category' axis");
                return;
            }
            final Set<Double> spans = new LinkedHashSet<>();
            for (int i = 0; i < ranges.size(); i++) {
                final Double span = rangeSpan(ranges.get(i), type, base + "/ranges/" + i);
                if (span != null && !spans.add(span)) {
                    err(base + "/ranges/" + i, "duplicate range: " + ranges.get(i).asText());
                }
            }
            final JsonNode range = xAxis.path("range");
            if (!range.isMissingNode() && !range.isNull()) {
                final Double declared = rangeSpan(range, type, null);
                if (declared != null && !spans.contains(declared)) {
                    err(base + "/range", "the default xAxis.range must be one of xAxis.ranges: "
                            + range.asText());
                }
            }
        }

        /**
         * One range's span in the axis kind's own units, or null when it does not parse. Reports the
         * grammar error at {@code errPath} when given one (the list checks each entry); a null path
         * means "just tell me the span" — the caller has already reported, or is cross-checking.
         */
        private @Nullable Double rangeSpan(final JsonNode node, final String type, final @Nullable String errPath) {
            if ("value".equals(type)) {
                if (node.isNumber() && Double.isFinite(node.asDouble()) && node.asDouble() > 0) {
                    return node.asDouble();
                }
                if (errPath != null) {
                    err(errPath, "a 'value' axis range must be a positive number: " + node.asText());
                }
                return null;
            }
            // The pattern admits any digit count, so an absurd but syntactically valid duration
            // ("9999999999999999999s") would overflow a long — parsed leniently to a double so an
            // over-large range is a validation ERROR below, never an exception escaping the
            // validator.
            if (node.isTextual() && RANGE_DURATION.matcher(node.asText()).matches()) {
                final String text = node.asText();
                final double count = Double.parseDouble(text.substring(0, text.length() - 1));
                final double span = count * Objects.requireNonNull(RANGE_UNIT_MS.get(text.charAt(text.length() - 1)),
                        "RANGE_DURATION admits only a unit RANGE_UNIT_MS maps");
                if (Double.isFinite(span)) {
                    return span;
                }
            }
            if (errPath != null) {
                err(errPath, "a 'time' axis range must be a duration like '5m' "
                        + "(<positive integer><s|m|h|d>): " + node.asText());
            }
            return null;
        }

        /** legendPosition (charts.md T13, #117): optional; when present it must be the enum. */
        private void validateLegendPosition(final JsonNode config, final String base) {
            final JsonNode legendPosition = config.path("legendPosition");
            if (!legendPosition.isMissingNode() && !legendPosition.isNull()
                    && !"top".equals(legendPosition.asText())
                    && !"bottom".equals(legendPosition.asText())) {
                err(base + "/config/legendPosition",
                        "legendPosition must be 'top' or 'bottom': " + legendPosition.asText());
            }
        }

        /**
         * The gauge binding (features/charts/gauge.md T16, #123): {@code gauge.keyValue} selects the row
         * whose SINGLE declared key column equals it (keyless/composite-key tables rejected — the
         * key→column derivation must be unambiguous), {@code gauge.column} is the bound value. For
         * source tables, and virtual ones when the inputs carry their schema (#272), the key entry and
         * column must be declared and the column numeric. A linking
         * {@code filter} OR {@code resubscribe} consume is rejected: both overlay reactions
         * replace the filter wholesale (the design-review round-2 hazard), and a single-value
         * dial has no scope for a link to re-point.
         */
        private void validateGauge(final JsonNode view, final JsonNode config, final String table,
                final String base) {
            final JsonNode gauge = config.path("gauge");
            if (!gauge.isObject()) {
                err(base + "/config/gauge", "a gauge chart requires a 'gauge' binding");
                return;
            }
            final JsonNode keyValue = gauge.path("keyValue");
            if (!keyValue.isTextual() || keyValue.asText().isEmpty()) {
                // Jackson coerces a JSON number to text, but the client's strict parse drops the
                // binding — accepting it here would let a server-valid doc be silently altered at
                // runtime (the validateLinkRules precedent).
                err(base + "/config/gauge/keyValue", "gauge requires a non-empty string 'keyValue'");
            }
            final JsonNode columnNode = gauge.path("column");
            final String column = columnNode.isTextual() ? columnNode.asText() : "";
            if (column.isEmpty()) {
                err(base + "/config/gauge/column", "gauge requires a string 'column'");
            }
            if ((!gauge.path("min").isMissingNode() && !gauge.path("min").isNumber())
                    || (!gauge.path("max").isMissingNode() && !gauge.path("max").isNumber())) {
                err(base + "/config/gauge", "gauge min/max must be numbers");
            }
            final List<String> keys = tableKeys.get(table);
            if (keys != null && keys.size() != 1) {
                // key[] is declared on BOTH table kinds — this rule never skips (a virtual table
                // slipping through yielded an unfiltered subscribe behind a forever-awaiting dial).
                err(base + "/config/gauge", "gauge requires a table with exactly one declared key "
                        + "column (found " + keys.size() + " on '" + table + "')");
            }
            final Map<String, String> columns = chartColumns(table);
            if (columns != null && keys != null) {
                if (keys.size() == 1 && !columns.containsKey(keys.get(0))) {
                    err(base + "/config/gauge", "table '" + table + "' key column '" + keys.get(0)
                            + "' is not a declared column");
                }
                if (!column.isEmpty() && !columns.containsKey(column)) {
                    err(base + "/config/gauge/column", "unknown column: " + column);
                } else if (!column.isEmpty()
                        && !NUMERIC_COLUMN_TYPES.contains(columns.get(column))) {
                    err(base + "/config/gauge/column", "gauge column '" + column
                            + "' must be numeric (int64/float64/decimal), is: " + columns.get(column));
                }
            }
            final double min = gauge.path("min").asDouble(0);
            final double max = gauge.path("max").asDouble(100);
            if (min >= max) {
                err(base + "/config/gauge", "gauge requires min < max (min=" + min + ", max=" + max + ")");
            }
            for (final JsonNode consume : view.path("linking").path("consumes")) {
                final String reaction = consume.path("reaction").asText("");
                // BOTH overlay reactions replace the subscription filter wholesale (the link
                // coordinator treats filter and resubscribe as one overlay path) — either would
                // clobber the row binding.
                if ("resubscribe".equals(reaction) || "filter".equals(reaction)) {
                    err(base + "/linking", "a gauge view cannot declare a '" + reaction
                            + "' consume (the subscription filter IS the row binding)");
                }
            }
        }

        /**
         * The pie binding (features/charts/pie.md T18, #124): rows-as-slices — {@code category}
         * labels, numeric {@code value} sizes, top-N membership via the server-sorted window
         * ({@code limit} 1..50, default 10). For source tables, and virtual ones when the inputs carry
         * their schema (#272), both columns must be declared and {@code value} numeric.
         */
        private void validatePie(final JsonNode config, final String table, final String base) {
            final JsonNode pie = config.path("pie");
            if (!pie.isObject()) {
                err(base + "/config/pie", "a pie chart requires a 'pie' binding");
                return;
            }
            final JsonNode category = pie.path("category");
            if (!category.isTextual() || category.asText().isEmpty()) {
                err(base + "/config/pie/category", "pie requires a non-empty string 'category'");
            }
            final JsonNode valueNode = pie.path("value");
            final String value = valueNode.isTextual() ? valueNode.asText() : "";
            if (value.isEmpty()) {
                err(base + "/config/pie/value", "pie requires a string 'value'");
            }
            final Map<String, String> columns = chartColumns(table);
            if (columns != null) {
                if (category.isTextual() && !category.asText().isEmpty()
                        && !columns.containsKey(category.asText())) {
                    err(base + "/config/pie/category", "unknown column: " + category.asText());
                }
                if (!value.isEmpty() && !columns.containsKey(value)) {
                    err(base + "/config/pie/value", "unknown column: " + value);
                } else if (!value.isEmpty() && !NUMERIC_COLUMN_TYPES.contains(columns.get(value))) {
                    err(base + "/config/pie/value", "pie value column '" + value
                            + "' must be numeric (int64/float64/decimal), is: " + columns.get(value));
                }
            }
            final JsonNode limit = pie.path("limit");
            if (!limit.isMissingNode() && (!limit.isIntegralNumber()
                    || limit.asInt() < 1 || limit.asInt() > 50)) {
                err(base + "/config/pie/limit", "pie limit must be an integer in 1..50: " + limit);
            }
        }

        /**
         * A chart view (features/charts.md): a bound table, a known chart type, and — per type —
         * either the cartesian requirements (x-axis column + at least one series binding a `column`)
         * or the gauge binding ({@link #validateGauge}, T16). Cartesian column
         * bindings are checked against the table's columns by {@link ChartColumns} (T9, #272); the
         * chartType↔binding coupling for cartesian types is not enforced here.
         */
        private void validateChart(final JsonNode view, final String base) {
            final String table = view.path("table").asText("");
            if (table.isEmpty()) {
                err(base + "/table", "a chart view requires a 'table'");
            } else if (!tableIds.contains(table)) {
                err(base + "/table", "unknown table: " + table);
            }
            final JsonNode config = view.path("config");
            final String chartType = config.path("chartType").asText("");
            if (ChartColumns.CANDLESTICK.equals(chartType)) {
                err(base + "/config/chartType", "chartType 'candlestick' " + ChartColumns.MOVED);
            } else if (!CHART_TYPES.contains(chartType)) {
                err(base + "/config/chartType", "unknown chart type: " + chartType);
            }
            if ("pie".equals(chartType)) {
                // The category→value snapshot binding (features/charts/pie.md T18, metadataVersion
                // 1.4): pie replaces xAxis/series like gauge. Link overlays are ALLOWED (the pie's
                // subscription uses sort + window, never the filter) — no consume rejection here.
                if (!schema14) {
                    err(base + "/config/chartType", "chartType 'pie' requires metadataVersion 1.4+");
                }
                validatePie(config, table, base);
                validateLegendPosition(config, base);
                validateTitlePosition(config, base);
                return;
            }
            if ("gauge".equals(chartType)) {
                // The single-value binding (features/charts/gauge.md T16, metadataVersion 1.3): gauge
                // replaces xAxis/series — the cartesian requirements below do not apply.
                if (!schema13) {
                    err(base + "/config/chartType", "chartType 'gauge' requires metadataVersion 1.3+");
                }
                validateGauge(view, config, table, base);
                validateLegendPosition(config, base);
                validateTitlePosition(config, base);
                return;
            }
            if (config.path("xAxis").path("column").asText("").isEmpty()) {
                err(base + "/config/xAxis", "a chart requires an 'xAxis.column'");
            }
            validateXAxisRange(config.path("xAxis"), base + "/config/xAxis");
            validateLegendPosition(config, base);
            validateTitlePosition(config, base);
            final JsonNode series = config.path("series");
            if (!series.isArray() || series.isEmpty()) {
                err(base + "/config/series", "a chart requires at least one series");
                return;
            }
            for (int s = 0; s < series.size(); s++) {
                final JsonNode ser = series.get(s);
                final String sbase = base + "/config/series/" + s;
                requireString(sbase + "/id", ser.path("id"));
                if (ser.path("column").asText("").isEmpty()) {
                    err(sbase, "a chart series requires a 'column'");
                }
                ChartColumns.refuseCandlestickBindings(ser, sbase, this::err);
            }
            ChartColumns.checkCartesian(config, base, chartColumns(table), this::err);
        }

        private void validateCommands() {
            forEach("commands", (i, node, base) -> {
                requireId(base + "/id", node.path("id"));
                requireString(base + "/title", node.path("title"));
                requireString(base + "/source", node.path("source"));
                final String source = node.path("source").asText("");
                if (!source.isEmpty() && !dataSourceIds.contains(source)) {
                    err(base + "/source", "unknown data source: " + source);
                }
                requireRoles(base, node);
                // R12 / forms.md T10: every command needs failover guidance for COMMAND_TIMEOUT.
                if (node.path("unknownOutcomeGuidance").asText("").isBlank()) {
                    err(base + "/unknownOutcomeGuidance", "command requires 'unknownOutcomeGuidance'");
                }
                CommandDefaults.check(node, base, this::err);
                final JsonNode params = node.path("params");
                if (params.isArray()) {
                    for (int j = 0; j < params.size(); j++) {
                        requireId(base + "/params/" + j + "/id", params.get(j).path("id"));
                        final String ptype = params.get(j).path("type").asText("");
                        if (!CommandRules.PARAM_TYPES.contains(ptype)) {
                            err(base + "/params/" + j + "/type", "unknown param type: " + ptype);
                        } else if ("list".equals(ptype)) {
                            // A `list` param needs an `items` scalar type (#67) — one of the seven scalars,
                            // never `list` (no nested lists), so the client's compiled item contract is valid.
                            final String items = params.get(j).path("items").asText("");
                            if (!CommandRules.LIST_ITEM_TYPES.contains(items)) {
                                err(base + "/params/" + j + "/items",
                                        "a list param requires an 'items' scalar type (one of "
                                                + CommandRules.LIST_ITEM_TYPES + "): " + items);
                            }
                        }
                    }
                }
            });
            // timeoutMs, the adapter group and the param declarations: the rules the catalog compile
            // enforces at activation and boot, from one copy (#313).
            CommandRules.check(root, this::err);
        }

        /**
         * Menu validation is version-conditional (ADR-0022; doc 07 §Menus). From metadataVersion 1.1 an
         * ALLOW-LIST applies: {@code builtin} (whose action must be a supported builtin) and
         * {@code separator} only — {@code open-panel} was removed, and an unknown type fails fast with an
         * error naming it. A 1.0 document keeps the 1.0 rules: {@code open-panel} is legal (and its panel
         * must exist), unknown types pass silently (rendered as nothing) — stored 1.0 documents are
         * immutable and keep serving.
         */
        private void validateMenus() {
            forEach("menus", (i, node, base) -> {
                requireId(base + "/id", node.path("id"));
                final JsonNode items = node.path("items");
                if (!items.isArray()) {
                    return;
                }
                for (int j = 0; j < items.size(); j++) {
                    final JsonNode item = items.get(j);
                    final String type = item.path("type").asText("");
                    final String ibase = base + "/items/" + j;
                    AssetRef.checkIcon(item.path("icon"), ibase + "/icon", this::err);
                    if (schema11) {
                        if ("open-panel".equals(type)) {
                            err(ibase + "/type",
                                    "menu item type 'open-panel' was removed at metadataVersion 1.1 "
                                            + "(ADR-0022): panels open via the panel-catalog dialog");
                        } else if (!MENU_ITEM_TYPES_1_1.contains(type)) {
                            err(ibase + "/type", "unknown menu item type: '" + type
                                    + "' (allowed: " + new TreeSet<>(MENU_ITEM_TYPES_1_1) + ")");
                        } else if ("builtin".equals(type)
                                && !SUPPORTED_BUILTINS.contains(item.path("action").asText(""))) {
                            err(ibase + "/action", "unknown builtin: '" + item.path("action").asText("")
                                    + "' (supported: " + new TreeSet<>(SUPPORTED_BUILTINS) + ")");
                        }
                    } else if ("open-panel".equals(type)) {
                        final String panel = item.path("panel").asText("");
                        if (panel.isEmpty()) {
                            err(ibase + "/panel", "open-panel requires a 'panel'");
                        } else if (!panelIds.contains(panel)) {
                            err(ibase + "/panel", "unknown panel: " + panel);
                        }
                    }
                }
            });
        }

        /**
         * The optional {@code dialogs} block (ADR-0022; doc 07): per KNOWN dialog id the app may narrow
         * the presentation ceiling and set the default. {@code presentations} must be a non-empty subset
         * of the ceiling containing at least one non-{@code window} entry; {@code default}, when present,
         * must be in {@code presentations}. An unknown dialog id is ignored (forward-compatible, the
         * chrome-container rule). The table MUST stay in step with the interpreter's KNOWN_DIALOGS.
         */
        private void validateDialogs() {
            final JsonNode dialogs = root.path("dialogs");
            if (dialogs.isMissingNode() || dialogs.isNull()) {
                return;
            }
            if (!dialogs.isObject()) {
                err("/dialogs", "dialogs must be an object");
                return;
            }
            for (final Map.Entry<String, List<String>> known : KNOWN_DIALOGS.entrySet()) {
                final JsonNode node = dialogs.path(known.getKey());
                if (node.isMissingNode() || node.isNull()) {
                    continue;
                }
                final String base = "/dialogs/" + known.getKey();
                if (!node.isObject()) {
                    err(base, "a dialogs entry must be an object");
                    continue;
                }
                final List<String> ceiling = known.getValue();
                final JsonNode presentations = node.path("presentations");
                final List<String> allowed = new ArrayList<>();
                if (!presentations.isMissingNode()) {
                    if (!presentations.isArray() || presentations.isEmpty()) {
                        err(base + "/presentations", "presentations must be a non-empty array");
                    } else {
                        for (int i = 0; i < presentations.size(); i++) {
                            final String p = presentations.get(i).asText("");
                            if (!ceiling.contains(p)) {
                                err(base + "/presentations/" + i, "'" + p
                                        + "' is not in this dialog's ceiling " + ceiling);
                            } else {
                                allowed.add(p);
                            }
                        }
                        if (!allowed.isEmpty() && allowed.stream().allMatch("window"::equals)) {
                            err(base + "/presentations",
                                    "presentations needs at least one non-window entry");
                        }
                    }
                }
                final JsonNode dflt = node.path("default");
                if (!dflt.isMissingNode()) {
                    final List<String> in = allowed.isEmpty() ? ceiling : allowed;
                    if (!in.contains(dflt.asText(""))) {
                        err(base + "/default", "default '" + dflt.asText("")
                                + "' is not among the allowed presentations " + in);
                    }
                }
            }
        }

        /**
         * App {@code settings[]}: from metadataVersion 1.1 the framework-emitted namespaces
         * ({@code chrome.*}, {@code theme.*}, {@code dialog.*}, {@code sound.*}) are rejected at publish —
         * the client has always silently filtered them; 1.1 makes the collision visible to the author (ADR-0022).
         */
        private void validateSettings() {
            forEach("settings", (i, node, base) -> {
                // ADR-0026: the asset check is deliberately NOT version-gated, because the CLIENT is
                // not — interpreter.ts reads root['settings'] at every metadataVersion, so a 1.0
                // document's soundRef default reaches new Audio() exactly like a 1.1 one. Gating it
                // with the rules below would leave a publishable bypass at the older version.
                AssetRef.checkSettingDeclaration(node, base, this::err);
                SettingValues.checkDefault(node, base, this::err);
                ViewBindings.checkAppSettingId(node.path("id").asText(""), base + "/id", given.viewTypes(), this::err);
                if (!schema11) {
                    return;
                }
                final String id = node.path("id").asText("");
                ChromePins.checkSettingId(id, base + "/id", schema19, this::err);
                for (final String prefix : RESERVED_SETTING_PREFIXES) {
                    if (id.startsWith(prefix)) {
                        err(base + "/id", "setting id namespace '" + prefix
                                + "*' is reserved for framework-emitted declarations");
                    }
                }
                // The `action` type is framework-only (ADR-0023): a metadata-declared action would be
                // a second action mechanism outside the actions framework, with a handler publish
                // validation can never see. From 1.2 the collision is visible; older documents keep
                // the client's silent drop (unknown type).
                if (schema12 && "action".equals(node.path("type").asText(""))) {
                    err(base + "/type",
                            "setting type 'action' is framework-only; declare user actions in actions[]");
                }
            });
        }

        /**
         * Validate the top-level global `actions[]` (ADR-0019). The panel/view/row scoped `actions[]` are
         * validated where the panels are walked ({@link #validatePanels}); each scope is an independent
         * name namespace (the client registry dedupes per scope, nearest-wins across the inheritance chain).
         */
        private void validateActions() {
            validateActionList(root.path("actions"), "/actions", Scope.GLOBAL, null, null, null);
        }

        /**
         * Validate one scope's `actions[]` (ADR-0019, global/panel/view/row). Each action needs a unique
         * `name` within the list (outside the reserved `legacy-menu:` namespace) and a `target` declaring
         * EXACTLY ONE of `command`/`builtin`/`openPanel`/`intent`: `openPanel` → a known panel, `builtin` →
         * a supported framework builtin, `command` → a known command whose params cover the `bind`. The
         * guard/bind EXPRESSIONS are parse-checked with the shared action-expression grammar (B5b-2), so a
         * document that publishes can't silently drop an action client-side. `selection` and `intent`
         * are accepted; `mode`/`confirm` are checked by {@link ActionControls} (ADR-0029 §9b).
         */
        private void validateActionList(final JsonNode actions, final String base, final Scope scope,
                final @Nullable String panelId, final @Nullable String viewId, final @Nullable String renderedViewId) {
            if (actions.isMissingNode() || actions.isNull()) {
                return;
            }
            if (!actions.isArray()) {
                err(base, "actions must be an array");
                return;
            }
            final Set<String> names = new HashSet<>();
            for (int i = 0; i < actions.size(); i++) {
                final JsonNode node = actions.get(i);
                final String abase = base + "/" + i;
                final JsonNode nameNode = node.path("name");
                if (!nameNode.isTextual() || nameNode.asText().isBlank()) {
                    // A non-string / blank name is dropped by the interpreter; reject it so a document that
                    // publishes matches what the client renders.
                    err(abase + "/name", "action requires a non-empty string 'name'");
                } else {
                    final String name = nameNode.asText();
                    if (name.startsWith(LEGACY_MENU_PREFIX)) {
                        err(abase + "/name", "action name may not use the reserved '" + LEGACY_MENU_PREFIX
                                + "' namespace: " + name);
                    } else if (!names.add(name)) {
                        err(abase + "/name", "duplicate action name: " + name);
                    }
                }
                AssetRef.checkIcon(node.path("icon"), abase + "/icon", this::err);
                final boolean targetRequired =
                        ActionControls.check(node, abase,
                                new ActionControls.Site(scope, panelId, viewId, schema19, schema110), this::err,
                                root.path("settings"), root.path("commands"), root.path("tables"));
                final List<String> menuPath = ActionMenus.check(node, abase,
                        new ActionControls.Site(scope, panelId, viewId, schema19, schema110), this::err);
                if (schema19) {
                    // The RENDERED id, not the pinnable one. They differ for a view that declares no
                    // `id`: pinning withholds it deliberately (a defaulted id is a client invention and
                    // must never reach a stored pin list, slice 5's lesson), but the view still EXISTS
                    // and still draws a menu — so keying surfaces on the pinnable id made every
                    // collision under an id-less view invisible.
                    menuSurfaces.add(new ActionMenus.Entry(scope, panelId, renderedViewId, menuPath,
                            node.path("toolbars"), node.path("placement").asText(null), abase));
                }
                ActionControls.checkGuard(node, "enabledWhen", abase, this::err);
                ActionControls.checkGuard(node, "visibleWhen", abase, this::err);
                if (targetRequired) {
                    validateActionTarget(node.path("target"), abase + "/target");
                }
                // An action may carry `requiredRoles` (a client-side hide hint; the server entitlement-filters
                // delivery on it, #68) — validated as an array of role strings, like app/panel/command.
                requireRoles(abase, node);
            }
        }


        private void validateActionTarget(final JsonNode target, final String base) {
            if (!target.isObject()) {
                err(base, "action requires a 'target' object");
                return;
            }
            final List<String> declared = new ArrayList<>();
            for (final String key : ACTION_TARGET_KEYS) {
                if (target.has(key)) {
                    declared.add(key);
                }
            }
            if (declared.size() != 1) {
                err(base, "target must declare exactly one of " + ACTION_TARGET_KEYS + ", got " + declared);
                return;
            }
            // Every target's value is a string (a panel/command id, a builtin/intent name); a null/non-
            // string/blank value fails closed — the interpreter would drop it, so it must not publish.
            final String kind = declared.get(0);
            final JsonNode value = target.path(kind);
            if (!value.isTextual() || value.asText().isBlank()) {
                err(base + "/" + kind, kind + " target requires a non-empty string value");
                return;
            }
            final String ref = value.asText();
            switch (kind) {
                case "openPanel" -> {
                    if (!panelIds.contains(ref)) {
                        err(base + "/openPanel", "unknown panel: " + ref);
                    }
                }
                case "builtin" -> {
                    if (!SUPPORTED_BUILTINS.contains(ref)) {
                        err(base + "/builtin", "unsupported builtin: " + ref);
                    }
                }
                case "command" -> {
                    // A bad command ref is a publish-time error; a present `bind` must be an object whose
                    // every value is an action-expression string (a non-object / non-string value fails the
                    // interpreter's commandTarget, dropping the whole action — so it must not publish), and
                    // each key must be a real param of the target command (ADR-0019 B5b): a typo binds a
                    // value the form would silently ignore.
                    if (!commandIds.contains(ref)) {
                        err(base + "/command", "unknown command: " + ref);
                    } else if (target.has("bind")) {
                        validateCommandBind(target.path("bind"), base + "/bind", ref);
                    }
                    validateBulkMode(target, base, ref);
                }
                case "intent" -> {
                    // An intent must be handled by SOME panel (`panels[].intents`, #69) — else the client
                    // would raise it and find no handler; a typo now fails publish instead of
                    // accept-then-silently-drop. Handlers are collected in the first pass, so a handler in a
                    // LATER panel still resolves.
                    if (!handledIntents.contains(ref)) {
                        err(base + "/intent", "unknown intent (no panel handles it): " + ref);
                    }
                    // An optional FDC3 `context` must be a JSON object with a non-empty string `type` — the
                    // interpreter's intentTarget drops the action otherwise, so it must not publish.
                    if (target.has("context")) {
                        final JsonNode context = target.path("context");
                        if (!context.isObject()) {
                            err(base + "/context", "intent context must be a JSON object");
                        } else if (!context.path("type").isTextual()
                                || context.path("type").asText().isBlank()) {
                            err(base + "/context/type", "intent context requires a non-empty string 'type'");
                        }
                    }
                }
                default -> { /* unreachable: ACTION_TARGET_KEYS is exhaustive over the switch */ }
            }
        }

        /**
         * Validate a command target's `bind` (ADR-0019 B5b): it must be an object, each key a real param of
         * the target command, and each value an action-expression string. Shape/type mismatches match what
         * the client's {@code commandTarget} drops, so publish-time accept tracks client render. Each bind
         * source is also parse-checked as an action expression (B5b-2).
         */
        private void validateCommandBind(final JsonNode bind, final String base, final String command) {
            CommandBinds.check(bind, base, command, commandParams.getOrDefault(command, Set.of()), this::err);
        }

        /**
         * Validate a command target's `bulk` mode (ADR-0019 B4a). Only {@code per-row} (fan out one
         * {@code COMMAND} per selected row) is supported today; {@code array} (a single call carrying a
         * {@code list} param) awaits slice-3 selection→array binding — the wire carrier + list param now
         * one {@code COMMAND} per selected row) or {@code array} (#67 slice 3: ONE command carrying a
         * {@code list} param collected from the selection). {@code array} additionally requires the action to
         * bind at least one of the command's {@code list} params (else the flag is decorative). It no longer
         * requires {@code mode: "form"}: that restriction existed only because {@code submit} was deferred
         * and would have been dropped client-side, and ADR-0029 slice 4 runs it. Anything else is unknown;
         * all rejections fail closed on the client too.
         */
        private void validateBulkMode(final JsonNode target, final String base, final String command) {
            if (!target.has("bulk")) {
                return;
            }
            final String bulk = target.path("bulk").asText("");
            if ("per-row".equals(bulk)) {
                return;
            }
            if ("array".equals(bulk)) {
                if (!bindsAListParam(target.path("bind"), command)) {
                    err(base + "/bulk", "bulk 'array' requires the action to bind at least one 'list' param of "
                            + "command " + command);
                }
                return;
            }
            err(base + "/bulk", "bulk mode must be 'per-row' or 'array': " + bulk);
        }

        /** Whether {@code bind} maps at least one of {@code command}'s {@code list} params (#67 slice 3). */
        private boolean bindsAListParam(final JsonNode bind, final String command) {
            if (!bind.isObject()) {
                return false;
            }
            final Set<String> listParams = commandListParams.getOrDefault(command, Set.of());
            final Iterator<String> names = bind.fieldNames();
            while (names.hasNext()) {
                if (listParams.contains(names.next())) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Validate the `chrome` block (ADR-0019): each container's `labelStyle`, when present, must be one
         * of {@code icon|text|both}. The framework owns the container set; unknown containers are ignored
         * (forward-compatible), like other additive metadata.
         */
        private void validateChrome() {
            final JsonNode chrome = root.path("chrome");
            if (chrome.isMissingNode() || chrome.isNull()) {
                return;
            }
            if (!chrome.isObject()) {
                err("/chrome", "chrome must be an object");
                return;
            }
            // Validate only the framework-owned containers; an unknown container is ignored (a Phase-A
            // client reads a fixed set, so an unrecognized one is inert, not an error).
            for (final String container : CHROME_CONTAINERS) {
                final JsonNode labelStyle = chrome.path(container).path("labelStyle");
                if (!labelStyle.isMissingNode() && !LABEL_STYLES.contains(labelStyle.asText(""))) {
                    err("/chrome/" + container + "/labelStyle",
                            "labelStyle must be one of " + LABEL_STYLES);
                }
            }
            ChromePins.checkTopbarPins(chrome, root.path("settings"), schema12, CLIENT_SETTING_TYPES,
                    CLIENT_SETTING_SCOPES, FRAMEWORK_PINNABLE_IDS, schema19, this::err);
            ChromePins.checkContainerPins(chrome, CHROME_CONTAINERS, schema19, this::err);
        }

        /**
         * App-defined themes (doc 07 `themes[]`) are registered by every client at boot, so an
         * unresolvable one bricks the app for every user. Reject at publish the two failure modes the
         * client cannot render: a token-reference CYCLE (the client resolver throws — a boot crash) and an
         * UNRESOLVED reference (the client tolerates it as '' at runtime, but doc 07 requires references to
         * resolve). The theme is normalized and merged onto the built-in base EXACTLY as the client does
         * (alias.ts key/ref aliasing, interpreter.ts empty-drop + series, resolve.ts merge order), so
         * the two languages agree on the actual token graph (#88). Tier-name matching, axis-sharing and the
         * WCAG AA contrast lint (doc 07) are a follow-up — this is the reference-graph check.
         */
        private void validateThemes() {
            // Collect the app themes that pass their ISOLATED check so the cross-axis pass below can pair
            // them (a theme that's already cyclic on its own is reported once here, not again per pair).
            final List<JsonNode> cleanColors = new ArrayList<>();
            final List<JsonNode> cleanDensities = new ArrayList<>();
            forEach("themes", (index, theme, base) -> {
                if (!theme.isObject()) {
                    err(base, "theme must be an object");
                    return;
                }
                final String tokenError = ThemeTokenValues.themeTokenError(theme); // CSS/markup in values (#310)
                if (tokenError != null) {
                    err(base, tokenError);
                    return;
                }
                // Density tokens are folded into the same merged map the client flattens (mode-agnostic), so
                // a cyclic density token (e.g. --sc-row-height: var(--sc-row-height)) is a boot crash too —
                // check it against a base like any color theme, just with the flat, un-aliased token map.
                final boolean density = "density".equals(theme.path("kind").asText("color"));
                final Map<String, String> merged;
                if (density) {
                    merged = new HashMap<>(TOKEN_BASE.get("light"));
                    overlayFlat(merged, theme.path("tokens"));
                } else {
                    merged = mergedColorTokens(theme);
                }
                if (checkTokenGraph(merged, base)) {
                    (density ? cleanDensities : cleanColors).add(theme);
                }
            });
            validateCrossAxisPairs(cleanColors, cleanDensities);
        }

        /**
         * A color token and a density token that reference each other pass their ISOLATED checks (each
         * resolves against the default partner) but cycle once that pair is the active selection — the
         * runtime flattens the two axes together. Built-ins carry no cross-axis edges, so only an
         * app-color × app-density pair can close such a loop; flatten each pair and reject a cycle (#88).
         */
        private void validateCrossAxisPairs(final List<JsonNode> colors, final List<JsonNode> densities) {
            for (final JsonNode color : colors) {
                final Map<String, String> colorMerged = mergedColorTokens(color);
                for (final JsonNode density : densities) {
                    final Map<String, String> merged = new HashMap<>(colorMerged);
                    overlayFlat(merged, density.path("tokens"));
                    if (hasAnyCycle(merged)) {
                        err("/themes", "cycle in theme token references across the color+density pair '"
                                + color.path("id").asText("") + "' + '" + density.path("id").asText("") + "'");
                    }
                }
            }
        }

        /**
         * The merged token map for a color theme, normalized like the client: base of the theme's mode, then
         * ref.ramps, then the series → `--sc-ref-series-N`, then aliased semantic, then aliased component.
         * Empty/non-string values are dropped (interpreter.ts strRecord); series comes from a top-level
         * `tokens.series` array when present, else `ref.series` (the resolver's order; read by the client
         * since #310); and seeds are NOT expanded to ramps (oklch generation is save-time only).
         */
        private Map<String, String> mergedColorTokens(final JsonNode theme) {
            final String mode = "dark".equals(theme.path("mode").asText("light")) ? "dark" : "light";
            final Map<String, String> merged = new HashMap<>(TOKEN_BASE.get(mode));
            final JsonNode tokens = theme.path("tokens");
            overlayFlat(merged, tokens.path("ref").path("ramps"));
            final JsonNode series = tokens.path("series");
            overlaySeries(merged, series.isArray() ? series : tokens.path("ref").path("series"));
            overlayAliased(merged, tokens.path("semantic"));
            overlayAliased(merged, tokens.path("component"));
            return merged;
        }

        /** Report a token-reference cycle + any unresolved refs; return true if there was NO cycle. */
        private boolean checkTokenGraph(final Map<String, String> merged, final String base) {
            // Cycle: a token whose var() chain revisits an in-progress node (mirrors the client throw).
            final Set<String> visiting = new HashSet<>();
            final Set<String> done = new HashSet<>();
            for (final String name : merged.keySet()) {
                if (hasTokenCycle(name, merged, visiting, done)) {
                    err(base, "cycle in theme token references involving: " + name);
                    return false; // one cycle report is enough; a broken graph would spam unresolved refs
                }
            }
            // Unresolved: a var(--sc-x) whose target isn't in the merged map (the client renders it as '').
            // A dangling ref is a leaf, never part of a cycle, so the theme is still safe to cross-pair.
            final Set<String> missing = new TreeSet<>();
            for (final String value : merged.values()) {
                for (final String ref : tokenRefs(value)) {
                    if (!merged.containsKey(ref)) {
                        missing.add(ref);
                    }
                }
            }
            for (final String ref : missing) {
                err(base, "theme references unknown token: " + ref);
            }
            return true;
        }

        /** Whether any token in the merged map is on a var()-reference cycle (used for cross-axis pairs). */
        private static boolean hasAnyCycle(final Map<String, String> merged) {
            final Set<String> visiting = new HashSet<>();
            final Set<String> done = new HashSet<>();
            for (final String name : merged.keySet()) {
                if (hasTokenCycle(name, merged, visiting, done)) {
                    return true;
                }
            }
            return false;
        }

        /** Overlay string, non-empty fields verbatim (no aliasing) — for ref.ramps and a density flat map. */
        private static void overlayFlat(final Map<String, String> merged, final JsonNode obj) {
            if (!obj.isObject()) {
                return;
            }
            for (final Map.Entry<String, JsonNode> field : obj.properties()) {
                final JsonNode value = field.getValue();
                if (value.isTextual() && !value.asText().isEmpty()) {
                    merged.put(field.getKey(), value.asText());
                }
            }
        }

        /** Overlay semantic/component: alias the KEY and any var() refs in the VALUE (alias.ts), drop empties. */
        private static void overlayAliased(final Map<String, String> merged, final JsonNode obj) {
            if (!obj.isObject()) {
                return;
            }
            for (final Map.Entry<String, JsonNode> field : obj.properties()) {
                final JsonNode value = field.getValue();
                if (value.isTextual() && !value.asText().isEmpty()) {
                    merged.put(alias(field.getKey()), aliasRefs(value.asText()));
                }
            }
        }

        /** Expand a filtered (non-empty string) ref.series list to `--sc-ref-series-N` (applyColorTiers). */
        private static void overlaySeries(final Map<String, String> merged, final JsonNode series) {
            if (!series.isArray()) {
                return;
            }
            int index = 0;
            for (final JsonNode entry : series) {
                if (entry.isTextual() && !entry.asText().isEmpty()) {
                    index++;
                    merged.put("--sc-ref-series-" + index, entry.asText());
                }
            }
        }

        /** The new anchor name for a (possibly pre-ADR-0020) token key — a no-op for new-vocabulary keys. */
        private static String alias(final String key) {
            return TOKEN_ALIASES.getOrDefault(key, key);
        }

        /** Rewrite any `var(--old)` references in a token value to their aliased anchor (alias.ts aliasValue). */
        private static String aliasRefs(final String value) {
            final Matcher matcher = VAR_REF.matcher(value);
            final StringBuilder out = new StringBuilder();
            while (matcher.find()) {
                matcher.appendReplacement(out, Matcher.quoteReplacement("var(" + alias(matcher.group(1)) + ")"));
            }
            matcher.appendTail(out);
            return out.toString();
        }

        private static boolean hasTokenCycle(final String name, final Map<String, String> tokens,
                final Set<String> visiting, final Set<String> done) {
            if (done.contains(name)) {
                return false;
            }
            if (!visiting.add(name)) {
                return true; // back-edge
            }
            for (final String dep : tokenRefs(tokens.getOrDefault(name, ""))) {
                // A dep absent from the map is a dangling ref (a leaf, reported separately), not a cycle.
                if (tokens.containsKey(dep) && hasTokenCycle(dep, tokens, visiting, done)) {
                    return true;
                }
            }
            visiting.remove(name);
            done.add(name);
            return false;
        }

        /** A virtual table referencing (transitively) itself is rejected (doc 07: cycles rejected). */
        private void detectVirtualTableCycles() {
            final Set<String> visiting = new HashSet<>();
            final Set<String> done = new HashSet<>();
            for (final String id : virtualTables.keySet()) {
                if (hasCycle(id, visiting, done)) {
                    err("/tables", "cycle in virtual table dependencies involving: " + id);
                    return; // one report is enough; the graph is malformed
                }
            }
        }

        private boolean hasCycle(final String id, final Set<String> visiting, final Set<String> done) {
            if (done.contains(id)) {
                return false;
            }
            if (!visiting.add(id)) {
                return true; // back-edge
            }
            for (final String dep : virtualDeps(id)) {
                if (hasCycle(dep, visiting, done)) {
                    return true;
                }
            }
            visiting.remove(id);
            done.add(id);
            return false;
        }

        /** Virtual tables this one depends on (pipeline input/right refs that are themselves virtual). */
        private Set<String> virtualDeps(final String id) {
            final Set<String> deps = new HashSet<>();
            final JsonNode pipeline = virtualTables.getOrDefault(id, MAPPER.nullNode()).path("pipeline");
            if (pipeline.isArray()) {
                for (final JsonNode op : pipeline) {
                    // Through pipelineRefs, so a `union`'s ARRAY inputs count as dependencies too:
                    // allow-listing the operator without this would let a cycle carried by
                    // `inputs[]` publish clean and break the cycle invariant this module documents.
                    for (final String ref : pipelineRefs(op).values()) {
                        if (virtualTables.containsKey(ref)) {
                            deps.add(ref);
                        }
                    }
                }
            }
            return deps;
        }

        private void forEach(final String section, final SectionCheck check) {
            final JsonNode array = root.path(section);
            if (array.isMissingNode() || array.isNull()) {
                return;
            }
            if (!array.isArray()) {
                err("/" + section, "must be an array");
                return;
            }
            for (int i = 0; i < array.size(); i++) {
                check.check(i, array.get(i), "/" + section + "/" + i);
            }
        }

        private void requireString(final String path, final JsonNode node) {
            if (!node.isTextual() || node.asText().isBlank()) {
                err(path, "required non-empty string is missing");
            }
        }

        private void requireId(final String path, final JsonNode node) {
            if (!node.isTextual()) {
                // A non-string id (e.g. a boolean/number) must not slip through via asText().
                err(path, "required id must be a string");
                return;
            }
            final String id = node.asText();
            if (id.isEmpty()) {
                err(path, "required id is missing");
            } else {
                // ONE rule, shared with TableParams — see MetadataIds for why it is a returned message
                // rather than a throw or an error sink.
                final String problem = MetadataIds.problem(id);
                if (problem != null) {
                    err(path, problem);
                }
            }
        }

        private void requireRoles(final String base, final JsonNode node) {
            RequiredRoles.check(base, node, this::err);
        }

        /** The `--sc-…` targets a token value references via `var(...)`, in source order (mirrors resolve.ts). */
        private static List<String> tokenRefs(final String value) {
            final List<String> refs = new ArrayList<>();
            final Matcher matcher = VAR_REF.matcher(value);
            while (matcher.find()) {
                refs.add(matcher.group(1));
            }
            return refs;
        }

        private void err(final String path, final String message) {
            errors.add(new MetadataError(path, message));
        }
    }

    @FunctionalInterface
    private interface SectionCheck {
        void check(int index, JsonNode node, String basePath);
    }
}
