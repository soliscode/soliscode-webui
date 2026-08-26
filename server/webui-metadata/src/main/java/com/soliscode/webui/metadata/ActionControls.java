package com.soliscode.webui.metadata;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.expr.ExprParseException;
import com.soliscode.webui.expr.ExprParser;

/**
 * The publish rules for an action's control type, glyphs and toggle state (ADR-0029 §1/§2/§4, #148).
 *
 * <p>Its own class rather than more of {@code MetadataValidator} for a mundane reason worth recording:
 * that file is at its 2,000-line Checkstyle cap, and had been for a while. The split follows
 * {@link AssetRef} — a cohesive rule, a static entry point, and an {@code err} sink so the caller keeps
 * ownership of error collection and paths.
 *
 * <p><strong>Every rule here is mirrored by an interpreter DROP</strong>, and the pair is pinned by
 * {@code metadata/vectors/actions-framework/}. Rejecting at publish exactly what the client would drop
 * is the point: a document that publishes and then renders a missing control is the divergence the
 * shared vectors exist to prevent.
 */
public final class ActionControls {

    /** The control types an action may render as (ADR-0029 §1); mirrors the client's ACTION_CONTROLS. */
    private static final Set<String> CONTROLS = Set.of("button", "toggle", "dropdown");

    /**
     * The namespaced-identifier rule, for an action name that has to survive being spelled as a
     * scope-qualified wire id. The same pattern {@code MetadataValidator.ID} applies to panel and
     * view ids, and the one {@code ActionId} enforces on both sides.
     */
    /** The invocation modes a command target may declare (ADR-0019; ADR-0029 §9b). */
    private static final Set<String> INVOCATION_MODES = Set.of("form", "submit");

    /** The placeholder names a `confirm` message may interpolate — mirrored in `confirm-message.ts`. */
    private static final Pattern CONFIRM_PLACEHOLDER = Pattern.compile("\\{([^{}]*)\\}");

    private static final Pattern CONFIRM_ROW_FIELD = Pattern.compile("^row\\.[A-Za-z0-9_-]+$");

    private static final Pattern ACTION_NAME_ID =
            Pattern.compile("^[A-Za-z][A-Za-z0-9]*([._-][A-Za-z0-9]+)*$");

    /** Framework-reserved settings prefixes; mirrors MetadataValidator's list and the client's drop. */
    private static final List<String> RESERVED_SETTING_PREFIXES =
            List.of("chrome.", "theme.", "dialog.", "sound.");

    /** Where an actions[] was declared — the scope rules of ADR-0029 §2 depend on it. */
    public enum Scope { GLOBAL, PANEL, VIEW, ROW }

    private ActionControls() {
    }

    /**
     * Validate `control`, `icons` and a toggle's `state` (ADR-0029 §1/§2/§4).
     *
     * <p>Every rule here is mirrored by an interpreter DROP, and the pair is pinned by
     * {@code metadata/vectors/actions-framework/}. Rejecting at publish what the client would drop is
     * the whole point: a document that publishes and then renders a missing control is the failure
     * this framework keeps having to chase.
     *
     * @return whether the action is expected to carry a {@code target}. False only for a well-formed
     *     settings-backed toggle, which declares none — the caller must then skip its target check, or
     *     the very action this method just accepted is rejected on the next line. The shared vectors
     *     caught exactly that, because the client synthesises the target and the server did not know to.
     */
    public static boolean check(final JsonNode action, final String base, final Scope scope,
            final BiConsumer<String, String> err) {
        return check(action, base, scope, err, null, null, null);
    }

    /**
     * As {@link #check(JsonNode, String, Scope, BiConsumer)}, additionally cross-checking a
     * settings-backed toggle against the document's {@code settings[]}, and a dropdown against the
     * document's {@code commands[]}, when those are given.
     *
     * <p>Two failures found in MR review that both publish and then do nothing at click time: a toggle
     * over a <strong>non-boolean</strong> setting, and one whose <strong>resolved scope</strong> the
     * declaration does not permit (a global toggle resolves to {@code app}, so a setting declared only
     * {@code ["global"]} rejects the write). {@code SettingsAccessor.set} refuses both, so the user gets
     * a control that moves and springs back — worse than one that was never published.
     */
    public static boolean check(final JsonNode action, final String base, final Scope scope,
            final BiConsumer<String, String> err, final JsonNode settings, final JsonNode commands,
            final JsonNode tables) {
        checkRowInline(action, base, err);
        final JsonNode controlNode = action.path("control");
        String control = "button";
        if (!controlNode.isMissingNode() && !controlNode.isNull()) {
            if (!controlNode.isTextual() || !CONTROLS.contains(controlNode.asText())) {
                err.accept(base + "/control", "unknown action control (expected one of "
                        + new TreeSet<>(CONTROLS) + ")");
                return true; // the remaining rules are control-dependent; one error is enough
            }
            control = controlNode.asText();
        }
        // EVERY control, not just a dropdown: a `defaultsFromServer` command's form is opened by a
        // button as readily as by anything else, so this rule cannot live in the dropdown branch —
        // where its `optionsFromServer` twin correctly does, that flag being dropdown-only.
        checkDefaultsAddressable(action, base, err, commands);
        checkInvocationMode(action, base, control, err);
        if ("submit".equals(action.path("target").path("mode").asText(""))) {
            // A submit-mode target opens no form, so it is under the same obligation a toggle and a
            // dropdown already carry: everything the command REQUIRES has to be bound already.
            // Without this a submit button publishes, renders, and then sends a command the server has
            // to reject — the control that works right up until it is used.
            checkRequiredBound(action, base, err, commands);
        }
        final boolean isDropdown = "dropdown".equals(control);
        if (isDropdown) {
            checkDropdown(action, base, err, commands);
            checkRequiredBound(action, base, err, commands);
            // Deliberately NOT returning here. An early return skipped the icons and `state` rules
            // below, so a dropdown declaring `icons: {on,off}` or a toggle's `state` published while
            // the client dropped it — parity drift found in MR review, and exactly the kind that
            // makes a document render a control nobody declared.
        }
        // `param` is the DROPDOWN's chosen value (§3). On anything else it is dead metadata that
        // publishes and means nothing — the client drops the action for it, so publish must too.
        if (!isDropdown && !action.path("target").path("param").isMissingNode()
                && !action.path("target").path("param").isNull()) {
            err.accept(base + "/target/param", "'param' is only valid on a dropdown");
        }
        // Same for `optionsFromServer` (§7): only a dropdown has a value set for the server to
        // replace, and elsewhere the flag would publish, mean nothing, and leave whoever wrote it
        // believing a round-trip happens.
        if (!isDropdown && action.path("optionsFromServer").asBoolean(false)) {
            err.accept(base + "/optionsFromServer", "'optionsFromServer' is only valid on a dropdown");
        }
        if (action.path("optionsFromServer").asBoolean(false)
                && !ACTION_NAME_ID.matcher(action.path("name").asText("")).matches()) {
            // The TRANSITIONAL half of ADR-0029 §7's identifier rule. An action asking the server for
            // its options has to be NAMEABLE on the wire, and the scope-qualified id refuses a name
            // carrying `:`, `/` or `#` — so without this the document publishes, the id cannot be
            // formatted, the server index silently omits it, and the author gets no diagnostic
            // anywhere. Which is exactly the failure a publish check exists to prevent.
            //
            // The general rule — every action name is an identifier — is BREAKING and rides
            // metadataVersion 1.9 with slices 2 and 3. This narrow one is deleted when it lands.
            err.accept(base + "/name", "an action declaring 'optionsFromServer' requires a namespaced "
                    + "identifier name (it must be addressable on the wire): "
                    + action.path("name").asText(""));
        }
        final boolean isToggle = "toggle".equals(control);
        final JsonNode icons = action.path("icons");
        final boolean hasIcons = !icons.isMissingNode() && !icons.isNull();
        final boolean hasIcon = resolvesToIcon(action.path("icon"));

        // Icons are exclusive BY CONTROL TYPE: a toggle's glyph IS its state, so a single `icon`
        // would render identically in both; a button has no second state for `icons` to describe.
        if (isToggle) {
            if (hasIcon) {
                err.accept(base + "/icon", "a toggle declares 'icons: { on, off }', not 'icon'");
            }
            if (!hasIcons) {
                err.accept(base + "/icons", "a toggle requires 'icons: { on, off }'");
            } else {
                AssetRef.checkIcon(icons.path("on"), base + "/icons/on", err);
                AssetRef.checkIcon(icons.path("off"), base + "/icons/off", err);
                // Resolvable, not merely present. The client's `iconRef()` turns null, "" and a
                // non-string alike into `undefined` and drops the toggle, so `isMissingNode()` alone
                // would accept three shapes the client refuses. MR review found the drift.
                if (!resolvesToIcon(icons.path("on")) || !resolvesToIcon(icons.path("off"))) {
                    err.accept(base + "/icons", "'icons' requires BOTH 'on' and 'off'");
                }
            }
        } else if (hasIcons) {
            err.accept(base + "/icons", "'icons' is only valid on a toggle (use 'icon')");
        }

        final JsonNode state = action.path("state");
        final boolean hasState = !state.isMissingNode() && !state.isNull();
        if (!isToggle) {
            if (hasState) {
                err.accept(base + "/state", "'state' is only valid on a toggle");
            }
            return true; // an error above; the target check still applies
        }
        if (!hasState) {
            err.accept(base + "/state", "a toggle requires a 'state' source");
            return true; // an error above; the target check still applies
        }
        final boolean bySetting = state.path("setting").isTextual()
                && !state.path("setting").asText().isBlank();
        final boolean byWhen = !state.path("when").isMissingNode() && !state.path("when").isNull();
        final boolean byTable = state.path("table").isTextual()
                && !state.path("table").asText().isBlank();
        final int sources = (bySetting ? 1 : 0) + (byWhen ? 1 : 0) + (byTable ? 1 : 0);
        if (sources != 1) {
            // Zero and several are the same defect: the control cannot say what it reflects.
            err.accept(base + "/state", "a toggle requires EXACTLY ONE of 'setting', 'when' or 'table'");
            return true; // an error above; the target check still applies
        }
        if (byTable) {
            checkBoundState(state, action, base, scope, err, tables);
            checkDataBackedTarget(action, base, err, commands);
            return true;
        }
        if (byWhen) {
            // §2 as AMENDED: row scope only. The pending rule needs the control to OBSERVE the
            // authoritative value, and the grid row is the only surface that does — a view toolbar
            // reads a selection snapshot pushed on selection change, not on a data rebind, so a
            // toggle there would show stale state and pend forever.
            if (scope != Scope.ROW) {
                err.accept(base + "/state", "a 'state.when' toggle is only valid at row scope");
            }
            // The target rules are shared with the bound form (checkDataBackedTarget, below).
            checkDataBackedTarget(action, base, err, commands);
            return true;
        }
        final boolean hasTarget = !action.path("target").isMissingNode()
                && !action.path("target").isNull();
        if (hasTarget) {
            // Flipping the setting IS the action; a target would be a second, unreachable effect.
            err.accept(base + "/target", "a settings-backed toggle declares no 'target'");
        }
        if (scope == Scope.ROW || scope == Scope.VIEW) {
            // No client store routes these: `withPanelScope` (#146) handles `panel` only, and view/row
            // fall through to the connection store, whose `scopePathId` throws. A toggle that publishes
            // and cannot write is the "moves and springs back" failure this rule exists to prevent.
            // `view` persistence is its own slice; `row` has no settings scope at all.
            err.accept(base + "/state", "a settings-backed toggle is not supported at "
                    + scope.name().toLowerCase(Locale.ROOT) + " scope yet");
        } else if (settings != null) {
            checkSettingBinding(state.path("setting").asText(), scope, base, err, settings);
        }
        // The one path with no target to check: a well-formed settings-backed toggle declares none.
        return false;
    }

    /**
     * Whether an icon node resolves to a glyph the way the client's {@code iconRef()} does: a non-empty
     * string token, or an object with a non-empty {@code asset}. Null, {@code ""}, a number and a bare
     * object all resolve to nothing there, so they must not count as present here.
     */
    private static boolean resolvesToIcon(final JsonNode node) {
        if (node.isTextual()) {
            return !node.asText().isEmpty();
        }
        return node.isObject() && node.path("asset").isTextual()
                && !node.path("asset").asText().isEmpty();
    }

    /**
     * A `row-inline` affordance may not declare a `selection` requirement (ADR-0029 §2 amendment).
     *
     * <p>ADR-0019's schema already says {@code selection} is <strong>view-scope only</strong>. An
     * inline affordance acts on the row it sits in and its context carries no selection, so the client
     * would evaluate the requirement against nothing and disable the control forever — and it does not
     * fall back to the row menu either, because that surface admits only unplaced or {@code context}
     * actions. Left legal, such an action publishes and then exists on no surface at all. Rejected
     * here so it cannot be written, rather than discovered missing.
     */
    private static void checkRowInline(final JsonNode action, final String base,
            final BiConsumer<String, String> err) {
        if (!"row-inline".equals(action.path("placement").asText(null))) {
            return;
        }
        final JsonNode selection = action.path("selection");
        if (!selection.isMissingNode() && !selection.isNull()) {
            err.accept(base + "/selection",
                    "a 'row-inline' action may not declare 'selection' (it acts on its own row)");
        }
    }

    /** The settings scope a toggle at {@code scope} reads and writes; mirrors the client's derivation. */
    private static String settingScopeFor(final Scope scope) {
        return switch (scope) {
            case PANEL -> "panel";
            default -> "app";
        };
    }



    /**
     * The target rules shared by BOTH data-backed toggle forms (ADR-0029 §2).
     *
     * <p>Each SETS a value, and only a {@code command} target carries one. An intent, an
     * {@code openPanel} or a builtin would publish cleanly and then refuse every click, the client
     * having no command to send — a control that publishes cleanly and is then not the control that
     * was declared.
     */
    private static void checkDataBackedTarget(final JsonNode action, final String base,
            final BiConsumer<String, String> err, final JsonNode commands) {
        final JsonNode target = action.path("target");
        if (target.isMissingNode() || target.isNull()) {
            err.accept(base + "/target", "a data-backed toggle requires a 'target'");
            return;
        }
        if (!target.path("command").isTextual()) {
            err.accept(base + "/target", "a data-backed toggle requires a 'command' target");
            return;
        }
        checkRequiredBound(action, base, err, commands);
    }

    /**
     * A bound toggle's {@code state: {table, key, column}} (ADR-0029 §2, slice 1b-2).
     *
     * <p>Three rules, each mirrored by an interpreter DROP:
     *
     * <ul>
     *   <li>the <strong>table</strong> is declared and has exactly ONE key column — a key expression
     *       resolves to one value, and a compound key has no single identity for it to be. The gauge
     *       already requires this, after an unfiltered subscribe once sat behind a forever-awaiting
     *       dial. The named {@code column} must be a declared {@code bool} column of it, because
     *       {@code Boolean("false")} is {@code true} and a string column would render the opposite of
     *       what it says. (A virtual table has no static schema, so its columns are not checked — the
     *       same carve-out every other column rule takes.)</li>
     *   <li>the <strong>key</strong> parses, and does not read {@code selection.rows}: that carries
     *       values frozen at the last selection-set change, so keying a live subscription off it
     *       rebuilds one layer down the staleness that forced the §2 amendment. A key must be an
     *       IDENTITY.</li>
     *   <li>{@code row.*} resolves only at <strong>row</strong> scope; nothing else carries a row.</li>
     * </ul>
     */
    private static void checkBoundState(final JsonNode state, final JsonNode action, final String base,
            final Scope scope, final BiConsumer<String, String> err, final JsonNode tables) {
        final String key = state.path("key").asText("");
        final String column = state.path("column").asText("");
        if (key.isEmpty() || column.isEmpty()) {
            err.accept(base + "/state", "a bound toggle requires a 'key' expression and a 'column'");
            return;
        }
        try {
            ExprParser.check(key);
        } catch (final ExprParseException e) {
            err.accept(base + "/state/key", "'key' is not a valid action expression: " + e.getMessage());
            return;
        }
        if (ExprParser.readsMember(key, "selection", "rows")) {
            err.accept(base + "/state/key", "a bound toggle's key may not read 'selection.rows' — it is "
                    + "a snapshot taken at the last selection change, not a row identity");
        }
        if (ExprParser.readsRoot(key, "selection") && !ExprParser.resolvesMembers(key, "selection")) {
            // Cannot be PROVEN not to read `rows`, and not proven safe is not safe. The client fails
            // closed on exactly the same condition.
            err.accept(base + "/state/key", "a bound toggle's key uses 'selection' in a way that cannot "
                    + "be analysed; name the member explicitly (e.g. 'selection.keys')");
        }
        if (ExprParser.readsRoot(key, "row") && scope != Scope.ROW) {
            err.accept(base + "/state/key", "a bound toggle's key reads 'row' but is declared at "
                    + scope.name().toLowerCase(Locale.ROOT) + " scope, which carries no row");
        }
        checkBoundTable(state.path("table").asText(""), column, base, err, tables);
    }

    /** The table/column half of {@link #checkBoundState}. */
    private static void checkBoundTable(final String table, final String column, final String base,
            final BiConsumer<String, String> err, final JsonNode tables) {
        if (tables == null) {
            return;
        }
        JsonNode decl = null;
        for (final JsonNode candidate : tables) {
            if (table.equals(candidate.path("id").asText(null))) {
                decl = candidate;
                break;
            }
        }
        if (decl == null) {
            err.accept(base + "/state/table", "unknown table: " + table);
            return;
        }
        if (decl.path("key").size() != 1) {
            err.accept(base + "/state/table", "a bound toggle requires a table with exactly one "
                    + "declared key column (found " + decl.path("key").size() + " on '" + table + "')");
        }
        if (!"source".equals(decl.path("type").asText("source"))) {
            return; // a virtual table has no static schema — column checks skip, as elsewhere
        }
        for (final JsonNode declared : decl.path("columns")) {
            if (column.equals(declared.path("id").asText(null))) {
                if (!"bool".equals(declared.path("type").asText(null))) {
                    err.accept(base + "/state/column", "a bound toggle requires a 'bool' column; '"
                            + column + "' is " + declared.path("type").asText("untyped"));
                }
                return;
            }
        }
        err.accept(base + "/state/column", "unknown column: " + column);
    }

    /**
     * A dropdown's rules (ADR-0029 §3): one action, one inline enum param.
     *
     * <p>The four conditions are one rule seen from different sides — <em>the user picks one value,
     * from a known set, for a param nothing else supplies</em>. Each is mirrored by an interpreter
     * DROP, because a dropdown that publishes and cannot complete its command is precisely the
     * "control that is not the control that was declared" this framework keeps producing.
     */
    private static void checkDropdown(final JsonNode action, final String base,
            final BiConsumer<String, String> err, final JsonNode commands) {
        final JsonNode target = action.path("target");
        final String commandId = target.path("command").asText("");
        if (commandId.isEmpty()) {
            err.accept(base + "/target", "a dropdown requires a 'command' target");
            return;
        }
        if (!target.path("param").isTextual()) {
            // TEXTUAL, not merely present: the client reads it with a string accessor, so a numeric
            // or boolean `param` publishes here and drops there. `asText` would have coerced it.
            err.accept(base + "/target/param", "a dropdown requires a 'param' to collect");
            return;
        }
        final String param = target.path("param").asText("");
        if (param.isEmpty()) {
            err.accept(base + "/target/param", "a dropdown requires a 'param' to collect");
            return;
        }
        if (!target.path("bulk").isMissingNode() && !target.path("bulk").isNull()) {
            // A dropdown submits ONE command carrying the picked value (§3); it never fans out. The
            // client's dropdown path returns before the bulk handling entirely, so a declared `bulk`
            // would be metadata that says one thing and does another.
            err.accept(base + "/target/bulk", "a dropdown does not support 'bulk'");
        }
        if (target.path("bind").path(param).isTextual()) {
            // A bound param is not the user's to choose: the picker's value would be overwritten on
            // submit, so the control would move and mean nothing.
            err.accept(base + "/target/param",
                    "a dropdown's param '" + param + "' must not also be bound");
            return;
        }
        if (commands == null) {
            return; // no command index supplied — the caller validates the reference separately
        }
        JsonNode command = null;
        for (final JsonNode candidate : commands) {
            if (commandId.equals(candidate.path("id").asText(null))) {
                command = candidate;
                break;
            }
        }
        if (command == null) {
            return; // an unknown command is its own error, reported by the target validator
        }
        JsonNode chosen = null;
        int unbound = 0;
        for (final JsonNode declared : command.path("params")) {
            final String id = declared.path("id").asText("");
            if (id.isEmpty()) {
                continue;
            }
            if (!target.path("bind").path(id).isTextual()) {
                unbound++;
            }
            if (param.equals(id)) {
                chosen = declared;
            }
        }
        if (chosen == null) {
            err.accept(base + "/target/param",
                    "dropdown param '" + param + "' is not a param of command " + commandId);
            return;
        }
        if (!"enum".equals(chosen.path("type").asText(null))) {
            err.accept(base + "/target/param", "a dropdown requires an 'enum' param; '" + param
                    + "' is " + chosen.path("type").asText("untyped"));
            return;
        }
        // STRING values, every one. The client keeps only the strings (`arr(...).filter(string)`), so
        // `values: [1]` would publish and then leave the client with an empty set, and a mixed array
        // would render a different option set than the document declares.
        int usable = 0;
        for (final JsonNode value : chosen.path("values")) {
            if (value.isTextual()) {
                usable++;
            } else {
                err.accept(base + "/target/param", "a dropdown's enum param '" + param
                        + "' declares a non-string value");
                return;
            }
        }
        if (usable == 0) {
            // Server-supplied option lists are §7 and arrive with slice 6; until then the declared set
            // is the only set there is, and an empty picker is not a control.
            err.accept(base + "/target/param",
                    "a dropdown's enum param '" + param + "' declares no values");
            return;
        }
        if (unbound != 1) {
            err.accept(base + "/target", "a dropdown must leave EXACTLY ONE param unbound (its own "
                    + "'param'); command " + commandId + " leaves " + unbound);
        }
    }

    /**
     * A toggle and a dropdown both SUBMIT, so every required param must already be supplied
     * (ADR-0029 §1). Unbound, the action publishes, renders, and then submits a command the server has
     * to reject — a control that works right up until it is used.
     */
    private static void checkRequiredBound(final JsonNode action, final String base,
            final BiConsumer<String, String> err, final JsonNode commands) {
        if (commands == null) {
            return;
        }
        final JsonNode target = action.path("target");
        final String commandId = target.path("command").asText("");
        if (commandId.isEmpty()) {
            return;
        }
        final String collected = target.path("param").asText("");
        for (final JsonNode candidate : commands) {
            if (!commandId.equals(candidate.path("id").asText(null))) {
                continue;
            }
            for (final JsonNode declared : candidate.path("params")) {
                final String id = declared.path("id").asText("");
                if (id.isEmpty() || id.equals(collected) || !declared.path("required").asBoolean(false)) {
                    continue;
                }
                if (!target.path("bind").path(id).isTextual()) {
                    err.accept(base + "/target/bind", "required param '" + id + "' of command "
                            + commandId + " is not bound; a " + controlName(action) + " submits "
                            + "without a form, so nothing else can supply it");
                }
            }
            return;
        }
    }

    /** The declared control, for a message that names what the author actually wrote. */
    private static String controlName(final JsonNode action) {
        final String control = action.path("control").asText("");
        return control.isEmpty() ? "button" : control;
    }

    /** Cross-check a settings-backed toggle against the document's {@code settings[]} (see above). */
    private static void checkSettingBinding(final String id, final Scope scope, final String base,
            final BiConsumer<String, String> err, final JsonNode settings) {
        for (final String reserved : RESERVED_SETTING_PREFIXES) {
            if (id.startsWith(reserved)) {
                // The client DROPS an app settings[] entry under a framework-reserved prefix, so a
                // toggle over one would pass a raw settings[] lookup here and then find no declaration
                // at runtime — publishable, and unable to write. Found in MR review round 2.
                err.accept(base + "/state",
                        "toggle references the framework-reserved id '" + id + "'");
                return;
            }
        }
        JsonNode decl = null;
        for (final JsonNode candidate : settings) {
            if (id.equals(candidate.path("id").asText(null))) {
                decl = candidate;
                break;
            }
        }
        if (decl == null) {
            // Framework-emitted ids (chrome.*, theme.*, dialog.*, sound.*) never appear in settings[]
            // and are not app-toggleable, so an unresolved id here is always an author error.
            err.accept(base + "/state", "toggle references an undeclared setting: " + id);
            return;
        }
        if (!"boolean".equals(decl.path("type").asText(null))) {
            err.accept(base + "/state", "a toggle requires a boolean setting; '" + id + "' is "
                    + decl.path("type").asText("untyped"));
        }
        final String required = settingScopeFor(scope);
        boolean permitted = false;
        for (final JsonNode declared : decl.path("scopes")) {
            permitted |= required.equals(declared.asText(null));
        }
        if (!permitted) {
            err.accept(base + "/state", "'" + id + "' does not declare the '" + required
                    + "' scope this action resolves to");
        }
    }

    /**
     * Parse-check an action guard (`enabledWhen`/`visibleWhen`) with the shared action-expression
     * grammar (ADR-0019 B5b-2), so server-valid metadata can't silently drop an action client-side.
 *
 * <p>Here rather than in {@code MetadataValidator} for the same reason as {@link #check}: it is a
 * per-action publish rule, and that file is at its 2,000-line cap.
     *
     * <p>Mirrors the client's guard semantics EXACTLY (see the interpreter's {@code guard}): an absent
     * or null guard is fine; a present non-string guard is a hard drop client-side, so it is rejected
     * here; and a string is TRIMMED, with blank meaning "no guard" rather than a parse error. That last
     * rule is why a guard and a `bind` value are not checked by the same helper — a blank bind source
     * IS a parse error client-side (it gets no trim/blank path).
     */
    /**
     * `mode` and `confirm` on a command target (ADR-0029 §9b).
     *
     * <p>Four rules, and each exists because the alternative is a declaration that publishes and then
     * means something other than what it says:
     *
     * <ul>
     *   <li><b>An unknown mode is rejected.</b> The client fails closed on one, so it would publish and
     *       the action would silently not exist.</li>
     *   <li><b>A non-button control may not declare {@code mode: "form"}.</b> A toggle sets a value and
     *       a dropdown carries its own single param — neither collects anything through a form, so this
     *       is a contradiction rather than a preference. An absent mode stays valid, and an explicit
     *       {@code submit} is accepted as a redundant restatement of what they already do.</li>
     *   <li><b>{@code confirm} requires an explicit {@code mode: "submit"}.</b> Under {@code form} it
     *       would gate OPENING the form rather than submitting the command — a question in front of a
     *       question. Requiring it EXPLICITLY also stops the legacy {@code bulk: "per-row"} + form
     *       spelling (which already submits without a form) from acquiring a confirmation while still
     *       calling itself a form.</li>
     *   <li><b>{@code confirm} is rejected on a toggle.</b> ADR-0029 §2's pending token is claimed at
     *       click and cleared only when authoritative data matches the requested state; a confirm opens
     *       a window between the two in which the data can move, so pending would either lie before a
     *       command exists or describe a click the eventual command no longer matches.</li>
     * </ul>
     *
     * <p>Placeholders are checked statically here: an unknown one would otherwise render as literal
     * brace text in front of a user about to confirm something irreversible.
     */
    private static void checkInvocationMode(final JsonNode action, final String base,
            final String control, final BiConsumer<String, String> err) {
        final JsonNode target = action.path("target");
        if (target.path("command").asText("").isEmpty()) {
            return; // `mode`/`confirm` are command-target concepts; other targets ignore them
        }
        final JsonNode modeNode = target.path("mode");
        final boolean modeDeclared = !modeNode.isMissingNode() && !modeNode.isNull();
        final String mode = modeNode.asText("");
        // ABSENT means `form`. PRESENT-but-not-one-of-the-two is an error, including a non-string and
        // an empty string: `asText("")` flattens `{}`, `[]`, `42` and `""` to the same value as an
        // omitted key, so without the declared check a malformed mode would quietly mean `form` — and
        // the author would never learn that the mode they wrote is not the one running.
        if (modeDeclared && !INVOCATION_MODES.contains(mode)) {
            err.accept(base + "/target/mode",
                    "invocation mode must be 'form' or 'submit': " + modeNode.toString());
            return;
        }
        if ("form".equals(mode) && !"button".equals(control)) {
            err.accept(base + "/target/mode", "a " + control
                    + " collects no parameters through a form; it is implicitly 'submit'");
        }
        final JsonNode confirmNode = target.path("confirm");
        if (confirmNode.isMissingNode() || confirmNode.isNull()) {
            return;
        }
        if (!confirmNode.isTextual() || confirmNode.asText("").isBlank()) {
            err.accept(base + "/target/confirm", "'confirm' must be a non-blank string");
            return;
        }
        if (!"submit".equals(mode)) {
            err.accept(base + "/target/confirm",
                    "'confirm' requires an explicit mode 'submit' (under 'form' it would gate opening "
                            + "the form, not submitting the command)");
        }
        if ("toggle".equals(control)) {
            err.accept(base + "/target/confirm",
                    "a toggle cannot declare 'confirm': its pending state is claimed at click, and a "
                            + "confirmation would open a window in which the data can change");
        }
        if ("dropdown".equals(control)) {
            // A dropdown submits the moment a value is picked, through its own path. There is nowhere
            // for a gate to sit that is not "after the user already chose", and a confirmation the
            // client never shows is worse than none — it publishes, and everyone believes it is there.
            err.accept(base + "/target/confirm",
                    "a dropdown cannot declare 'confirm': it submits the value the moment it is picked");
        }
        final Matcher placeholders = CONFIRM_PLACEHOLDER.matcher(confirmNode.asText(""));
        while (placeholders.find()) {
            final String name = placeholders.group(1).trim();
            if (!"selection.count".equals(name) && !"row.key".equals(name)
                    && !CONFIRM_ROW_FIELD.matcher(name).matches()) {
                err.accept(base + "/target/confirm", "unknown confirm placeholder '{" + name
                        + "}' (expected {selection.count}, {row.key} or {row.<column-id>})");
            }
        }
    }

    /**
     * An action aiming at a {@code defaultsFromServer} command must be NAMEABLE on the wire.
     *
     * <p>The same transitional rule `optionsFromServer` already carries, for the same reason and one
     * interaction earlier: the §7 request names the SCOPE-QUALIFIED action id, and the grammar refuses
     * a name carrying {@code :}, {@code /} or {@code #}. Without this the document publishes, the id
     * cannot be formatted, the client refuses to open the form, and the author gets no diagnostic
     * anywhere — a command that asked for server defaults and an action that can never request them.
     *
     * <p>Checked on the ACTION rather than the command because it is the action's name that has to be
     * spellable; the command only says that someone will ask. The general rule — every action name is
     * an identifier — is BREAKING and rides metadataVersion 1.9 with slices 2 and 3, which deletes
     * this one and its `optionsFromServer` twin together.
     */
    private static void checkDefaultsAddressable(final JsonNode action, final String base,
            final BiConsumer<String, String> err, final JsonNode commands) {
        final JsonNode target = action.path("target");
        final String commandId = target.path("command").asText("");
        if (commandId.isEmpty() || commands == null || !commands.isArray()) {
            return;
        }
        boolean defaultsFromServer = false;
        for (final JsonNode command : commands) {
            if (commandId.equals(command.path("id").asText(""))) {
                defaultsFromServer = command.path("defaultsFromServer").asBoolean(false);
                break;
            }
        }
        if (defaultsFromServer && !ACTION_NAME_ID.matcher(action.path("name").asText("")).matches()) {
            err.accept(base + "/name", "an action targeting a 'defaultsFromServer' command requires a "
                    + "namespaced identifier name (it must be addressable on the wire): "
                    + action.path("name").asText(""));
        }
    }

    public static void checkGuard(final JsonNode action, final String field, final String base,
        final BiConsumer<String, String> err) {
        final JsonNode guard = action.path(field);
        if (guard.isMissingNode() || guard.isNull()) {
            return;
        }
        if (!guard.isTextual()) {
            err.accept(base + "/" + field, field + " must be an action-expression string");
            return;
        }
        // Mirror the client's `const src = value.trim(); src === '' ? undefined : compile(src)`
        // EXACTLY. ExprParser.trim, not Java `trim()`/`strip()`: those disagree with JS about
        // U+001C-U+001F and about NBSP/NNBSP/BOM, in OPPOSITE directions. And the trim must happen
        // BEFORE the check, not just for the blank test — `check` enforces the source-length cap
        // before tokenizing, so a padded-but-short expression the client accepts would otherwise be
        // rejected here for length.
        final String src = ExprParser.trim(guard.asText());
        if (src.isEmpty()) {
            return; // blank ⇒ the client treats the guard as absent, not as an error
        }
        try {
            ExprParser.check(src);
        } catch (final ExprParseException e) {
            err.accept(base + "/" + field, field + " is not a valid action expression: " + e.getMessage());
        }
    }
}
