/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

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

    /** The invocation modes a command target may declare (ADR-0019; ADR-0029 §9b). */
    private static final Set<String> INVOCATION_MODES = Set.of("form", "submit");

    /** The placeholder names a `confirm` message may interpolate — mirrored in `confirm-message.ts`. */
    private static final Pattern CONFIRM_PLACEHOLDER = Pattern.compile("\\{([^{}]*)\\}");

    private static final Pattern CONFIRM_ROW_FIELD = Pattern.compile("^row\\.[A-Za-z0-9_-]+$");

    /** The framework's own action-name namespace, reserved from apps (see {@code checkReservedName}). */
    private static final String FRAMEWORK_NAME_PREFIX = "chrome.";

    /**
     * The namespaced-identifier rule, for an action name that has to survive being spelled as a
     * scope-qualified wire id. The same pattern {@code MetadataValidator.ID} applies to panel and
     * view ids, and the one {@code ActionId} enforces on both sides.
     */
    private static final Pattern ACTION_NAME_ID =
            Pattern.compile("^[A-Za-z][A-Za-z0-9]*([._-][A-Za-z0-9]+)*$");

    /**
     * The three chrome containers that are TOOLBARS and therefore pinnable (ADR-0029 §6). Deliberately
     * NOT {@code MetadataValidator.CHROME_CONTAINERS}, which also holds {@code menubar} and {@code row}:
     * those take a label style like the rest but neither is a toolbar and neither can hold a pin.
     * Mapped to the scope depth of the surface each one belongs to.
     */
    private static final Map<String, Integer> TOOLBAR_CONTAINERS =
            Map.of("topbar", 0, "panel-header", 1, "view-toolbar", 2);

    /** What an action may ask for in a container: pinned by default, or merely offerable. */
    private static final Set<String> TOOLBAR_STATES = Set.of("pinned", "available");

    /** Placements that survive 1.9 — {@code toolbar} and {@code overflow} become the pin model. */
    private static final Set<String> PLACEMENTS_1_9 = Set.of("menu", "context", "row-inline");

    /** Placements 1.9 rejects by name, so the error can say what replaced them. */
    private static final Set<String> TOOLBAR_PLACEMENTS = Set.of("toolbar", "overflow");

    /** Framework-reserved settings prefixes; mirrors MetadataValidator's list and the client's drop. */
    private static final List<String> RESERVED_SETTING_PREFIXES =
            List.of("chrome.", "theme.", "dialog.", "sound.");

    /** Where an actions[] was declared — the scope rules of ADR-0029 §2 depend on it. */
    public enum Scope {
        /** The document's top-level {@code actions[]}. */
        GLOBAL,
        /** A panel's {@code actions[]}. */
        PANEL,
        /** A view's {@code actions[]}. */
        VIEW,
        /** A view's {@code config.rowActions[]}. */
        ROW
    }

    /**
     * Where an action was declared and under which schema — everything the placement rules need that
     * the action node itself cannot say.
     *
     * <p>{@code viewId} is null unless a VIEW- or ROW-scope action's view declared an explicit
     * {@code id}. That distinction is load-bearing: a defaulted view id is a client invention (slice 5),
     * so an action beneath one cannot be spelled as a wire id and therefore cannot be pinned. The
     * interpreter already withholds {@code scopedId} in exactly that case, and this is the publish-side
     * half of the same rule.
     *
     * @param scope     where the action was declared
     * @param panelId   the enclosing panel's id, if any
     * @param viewId    the enclosing view's explicit id, or null (see above)
     * @param schema19  the document is metadataVersion 1.9+ (the pin model, required menu path)
     * @param schema110 the document is 1.10+ (a row-inline action must declare an icon, #158)
     */
    public record Site(Scope scope, @Nullable String panelId, @Nullable String viewId, boolean schema19,
            boolean schema110) {

        /** GLOBAL 0, PANEL 1, VIEW 2, ROW 3 — compared against a container's depth in {@link #check}. */
        private int depth() {
            return switch (scope) {
                case GLOBAL -> 0;
                case PANEL -> 1;
                case VIEW -> 2;
                case ROW -> 3;
            };
        }
    }

    private ActionControls() {
    }

    /**
     * Validate `control`, `icons`, a toggle's `state` and an action's placement (ADR-0029 §1/§2/§4/§6),
     * cross-checking a settings-backed toggle against the document's {@code settings[]} and a dropdown
     * against its {@code commands[]} when those are given.
     *
     * <p>Every rule here is mirrored by an interpreter DROP, and the pair is pinned by
     * {@code metadata/vectors/actions-framework/}. Rejecting at publish what the client would drop is
     * the whole point: a document that publishes and then renders a missing control is the failure
     * this framework keeps having to chase.
     *
     * <p>Two failures found in MR review that both publish and then do nothing at click time: a toggle
     * over a <strong>non-boolean</strong> setting, and one whose <strong>resolved scope</strong> the
     * declaration does not permit (a global toggle resolves to {@code app}, so a setting declared only
     * {@code ["global"]} rejects the write). {@code SettingsAccessor.set} refuses both, so the user gets
     * a control that moves and springs back — worse than one that was never published.
     *
     * @param action   the action node being checked
     * @param base     the action's JSON-pointer path, which every reported error path starts with
     * @param site     where the action was declared and under which schema
     * @param err      receives each violation as (JSON-pointer path, message)
     * @param settings the document's root {@code settings} node (a missing node when it declares none),
     *     which a settings-backed toggle is cross-checked against
     * @param commands the document's root {@code commands} node (a missing node when it declares none),
     *     which the command an action names (its target, a dropdown's options, its defaults) is checked
     *     against
     * @param tables   the document's root {@code tables} node (a missing node when it declares none),
     *     which a data-bound toggle state is checked against
     * @return whether the action is expected to carry a {@code target}. False only for a well-formed
     *     settings-backed toggle, which declares none — the caller must then skip its target check, or
     *     the very action this method just accepted is rejected on the next line. The shared vectors
     *     caught exactly that, because the client synthesises the target and the server did not know to.
     */
    public static boolean check(final JsonNode action, final String base, final Site site,
            final BiConsumer<String, String> err, final JsonNode settings, final JsonNode commands,
            final JsonNode tables) {
        checkReservedName(action, base, err);
        checkRowInline(action, base, err);
        checkPlacement(action, base, site, err);
        final String control = controlOf(action, base, err);
        if (control == null) {
            return true; // the remaining rules are control-dependent; one error is enough
        }
        // EVERY control, not just a dropdown: a `defaultsFromServer` command's form is opened by a
        // button as readily as by anything else, so this rule cannot live in the dropdown branch —
        // where its `optionsFromServer` twin correctly does, that flag being dropdown-only.
        checkDefaultsAddressable(action, base, err, commands, site.schema19());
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
        checkDropdownOnly(action, base, site, isDropdown, err);
        final boolean isToggle = "toggle".equals(control);
        checkIcons(action, base, isToggle, err);
        if (!isToggle) {
            final JsonNode state = action.path("state");
            if (!state.isMissingNode() && !state.isNull()) {
                err.accept(base + "/state", "'state' is only valid on a toggle");
            }
            return true; // an error above; the target check still applies
        }
        return checkToggleState(action, base, site.scope(), err, settings, commands, tables);
    }

    /**
     * The declared {@code control}, {@code button} when it is absent, or null — reporting why — when it
     * names no control this framework renders.
     */
    private static @Nullable String controlOf(final JsonNode action, final String base,
            final BiConsumer<String, String> err) {
        final JsonNode controlNode = action.path("control");
        if (controlNode.isMissingNode() || controlNode.isNull()) {
            return "button";
        }
        if (!controlNode.isTextual() || !CONTROLS.contains(controlNode.asText())) {
            err.accept(base + "/control", "unknown action control (expected one of "
                    + new TreeSet<>(CONTROLS) + ")");
            return null;
        }
        return controlNode.asText();
    }

    /** {@code target.param} and {@code optionsFromServer}, which only a dropdown may declare (§3, §7). */
    private static void checkDropdownOnly(final JsonNode action, final String base, final Site site,
            final boolean isDropdown, final BiConsumer<String, String> err) {
        // `param` is the DROPDOWN's chosen value (§3). On anything else it is dead metadata that
        // publishes and means nothing — the client drops the action for it, so publish must too.
        if (!isDropdown && !action.path("target").path("param").isMissingNode()
                && !action.path("target").path("param").isNull()) {
            err.accept(base + "/target/param", "'param' is only valid on a dropdown");
        }
        // Same for `optionsFromServer` (§7): only a dropdown has a value set for the server to
        // replace, and elsewhere the flag would publish, mean nothing, and leave whoever wrote it
        // believing a round-trip happens.
        final boolean optionsFromServer = action.path("optionsFromServer").asBoolean(false);
        if (!isDropdown && optionsFromServer) {
            err.accept(base + "/optionsFromServer", "'optionsFromServer' is only valid on a dropdown");
        }
        if (!site.schema19() && optionsFromServer
                && !ACTION_NAME_ID.matcher(action.path("name").asText("")).matches()) {
            // The TRANSITIONAL half of ADR-0029 §7's identifier rule. An action asking the server for
            // its options has to be NAMEABLE on the wire, and the scope-qualified id refuses a name
            // carrying `:`, `/` or `#` — so without this the document publishes, the id cannot be
            // formatted, the server index silently omits it, and the author gets no diagnostic
            // anywhere. Which is exactly the failure a publish check exists to prevent.
            //
            // From 1.9 the GENERAL rule in checkPlacement subsumes this one for every action, so it is
            // gated off there rather than deleted: a =<1.8 document still needs the narrow protection,
            // and running both would report the same name twice.
            err.accept(base + "/name", "an action declaring 'optionsFromServer' requires a namespaced "
                    + "identifier name (it must be addressable on the wire): "
                    + action.path("name").asText(""));
        }
    }

    /**
     * {@code icon} and {@code icons}, which are exclusive BY CONTROL TYPE: a toggle's glyph IS its
     * state, so a single {@code icon} would render identically in both; a button has no second state
     * for {@code icons} to describe.
     */
    private static void checkIcons(final JsonNode action, final String base, final boolean isToggle,
            final BiConsumer<String, String> err) {
        final JsonNode icons = action.path("icons");
        final boolean hasIcons = !icons.isMissingNode() && !icons.isNull();
        if (!isToggle) {
            if (hasIcons) {
                err.accept(base + "/icons", "'icons' is only valid on a toggle (use 'icon')");
            }
            return;
        }
        if (resolvesToIcon(action.path("icon"))) {
            err.accept(base + "/icon", "a toggle declares 'icons: { on, off }', not 'icon'");
        }
        if (!hasIcons) {
            err.accept(base + "/icons", "a toggle requires 'icons: { on, off }'");
            return;
        }
        AssetRef.checkIcon(icons.path("on"), base + "/icons/on", err);
        AssetRef.checkIcon(icons.path("off"), base + "/icons/off", err);
        // Resolvable, not merely present. The client's `iconRef()` turns null, "" and a
        // non-string alike into `undefined` and drops the toggle, so `isMissingNode()` alone
        // would accept three shapes the client refuses. MR review found the drift.
        if (!resolvesToIcon(icons.path("on")) || !resolvesToIcon(icons.path("off"))) {
            err.accept(base + "/icons", "'icons' requires BOTH 'on' and 'off'");
        }
    }

    /**
     * A toggle's {@code state} source: exactly one of a setting, a {@code when} expression or a bound table.
     *
     * @return the {@link #check} result: false only for a well-formed settings-backed toggle
     */
    private static boolean checkToggleState(final JsonNode action, final String base, final Scope scope,
            final BiConsumer<String, String> err, final JsonNode settings, final JsonNode commands,
            final JsonNode tables) {
        final JsonNode state = action.path("state");
        if (state.isMissingNode() || state.isNull()) {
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
            checkBoundState(state, base, scope, err, tables);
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
        checkSettingsToggle(action, state.path("setting").asText(), base, scope, err, settings);
        // The one path with no target to check: a well-formed settings-backed toggle declares none.
        return false;
    }

    /** A settings-backed toggle: no {@code target}, a routable scope, and a matching declaration. */
    private static void checkSettingsToggle(final JsonNode action, final String setting, final String base,
            final Scope scope, final BiConsumer<String, String> err, final JsonNode settings) {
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
        } else {
            checkSettingBinding(setting, scope, base, err, settings);
        }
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
     * The {@code chrome.} namespace is the FRAMEWORK's, for action names as it already is for setting
     * ids (ADR-0023) — checked at every metadataVersion, because the shadowing it prevents does not
     * depend on one.
     *
     * <p>The framework emits actions of its own now ({@code chrome.move-to-window}, #119), registered
     * at global scope so one declaration serves every panel header. Surface resolution is
     * NEAREST-SCOPE-WINS, so an app declaring a panel-scoped action with that same bare name would not
     * collide with it — it would silently replace it on that panel, keeping the affordance's place in
     * the header while running the app's target. A user reaching for "move this panel to another
     * window" would get whatever the document meant instead, which is a worse outcome than either a
     * publish error or a missing button.
     */
    private static void checkReservedName(final JsonNode action, final String base,
            final BiConsumer<String, String> err) {
        final String name = action.path("name").asText("");
        if (name.startsWith(FRAMEWORK_NAME_PREFIX)) {
            err.accept(base + "/name", "the '" + FRAMEWORK_NAME_PREFIX
                    + "' action-name namespace is reserved for the framework: " + name);
        }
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
     * <p>Each SETS a value, and only a {@code target.command} carries one. An intent, an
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
    private static void checkBoundState(final JsonNode state, final String base, final Scope scope,
            final BiConsumer<String, String> err, final JsonNode tables) {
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
        final String param = dropdownParam(target, commandId, base, err);
        if (param == null) {
            return;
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
        checkDropdownCommand(target, command, commandId, param, base, err);
    }

    /**
     * The command half of {@link #checkDropdown}: the collected param is one of the command's, a usable
     * enum, and the only one left unbound.
     */
    private static void checkDropdownCommand(final JsonNode target, final JsonNode command,
            final String commandId, final String param, final String base,
            final BiConsumer<String, String> err) {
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
        if (!checkDropdownValues(chosen, param, base, err)) {
            return;
        }
        if (unbound != 1) {
            err.accept(base + "/target", "a dropdown must leave EXACTLY ONE param unbound (its own "
                    + "'param'); command " + commandId + " leaves " + unbound);
        }
    }

    /**
     * The target half of {@link #checkDropdown}: a command, a string {@code param} nothing binds, and
     * no {@code bulk}.
     *
     * @return the param the dropdown collects, or null once a rule has failed that the command-side
     *     rules depend on
     */
    private static @Nullable String dropdownParam(final JsonNode target, final String commandId,
            final String base, final BiConsumer<String, String> err) {
        if (commandId.isEmpty()) {
            err.accept(base + "/target", "a dropdown requires a 'command' target");
            return null;
        }
        // TEXTUAL, not merely present: the client reads it with a string accessor, so a numeric
        // or boolean `param` publishes here and drops there. `asText` would have coerced it.
        if (!target.path("param").isTextual() || target.path("param").asText().isEmpty()) {
            err.accept(base + "/target/param", "a dropdown requires a 'param' to collect");
            return null;
        }
        final String param = target.path("param").asText();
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
            return null;
        }
        return param;
    }

    /**
     * The dropdown's chosen param is an {@code enum} with at least one value, every one a string.
     *
     * @return whether the param passed, so the unbound-count rule only runs over a usable picker
     */
    private static boolean checkDropdownValues(final JsonNode chosen, final String param, final String base,
            final BiConsumer<String, String> err) {
        if (!"enum".equals(chosen.path("type").asText(null))) {
            err.accept(base + "/target/param", "a dropdown requires an 'enum' param; '" + param
                    + "' is " + chosen.path("type").asText("untyped"));
            return false;
        }
        // STRING values, every one. The client keeps only the strings (`arr(...).filter(string)`), so
        // `values: [1]` would publish and then leave the client with an empty set, and a mixed array
        // would render a different option set than the document declares.
        int usable = 0;
        for (final JsonNode value : chosen.path("values")) {
            if (!value.isTextual()) {
                err.accept(base + "/target/param", "a dropdown's enum param '" + param
                        + "' declares a non-string value");
                return false;
            }
            usable++;
        }
        if (usable == 0) {
            // Server-supplied option lists are §7 and arrive with slice 6; until then the declared set
            // is the only set there is, and an empty picker is not a control.
            err.accept(base + "/target/param",
                    "a dropdown's enum param '" + param + "' declares no values");
            return false;
        }
        return true;
    }

    /**
     * A toggle and a dropdown both SUBMIT, so every required param must already be supplied
     * (ADR-0029 §1). Unbound, the action publishes, renders, and then submits a command the server has
     * to reject — a control that works right up until it is used.
     */
    private static void checkRequiredBound(final JsonNode action, final String base,
            final BiConsumer<String, String> err, final JsonNode commands) {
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
        checkConfirm(target.path("confirm"), mode, control, base, err);
    }

    /** The {@code confirm} half of {@link #checkInvocationMode}: where one may sit, and what it may say. */
    private static void checkConfirm(final JsonNode confirmNode, final String mode, final String control,
            final String base, final BiConsumer<String, String> err) {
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
        checkConfirmPlaceholders(confirmNode.asText(""), base, err);
    }

    /** Each {@code {placeholder}} in a {@code confirm} message names one the client interpolates. */
    private static void checkConfirmPlaceholders(final String confirm, final String base,
            final BiConsumer<String, String> err) {
        final Matcher placeholders = CONFIRM_PLACEHOLDER.matcher(confirm);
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
     * an identifier — is BREAKING and rides metadataVersion 1.9, from which {@code checkPlacement}
     * subsumes this rule and its {@code optionsFromServer} twin for every action, and both gate off.
     */
    private static void checkDefaultsAddressable(final JsonNode action, final String base,
            final BiConsumer<String, String> err, final JsonNode commands, final boolean schema19) {
        if (schema19) {
            return; // the general identifier rule already covers this name
        }
        final JsonNode target = action.path("target");
        final String commandId = target.path("command").asText("");
        if (commandId.isEmpty() || !commands.isArray()) {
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

    /**
     * Placement at metadataVersion 1.9 (ADR-0029 §6): `toolbars` replaces `primary` and the two toolbar
     * placements entirely, and an action must be reachable from a surface that actually renders.
     *
     * <p>Nothing here fires below 1.9 — a =<1.8 document keeps `primary`, `placement: "toolbar"` and
     * `placement: "overflow"`, and the client keeps its legacy toolbar split for them. That is the whole
     * of the version gate: one boolean, checked once, rather than a second set of rules threaded through
     * every branch.
     *
     * <p>There is deliberately NO reachability rule here, and one was written and withdrawn at the gate.
     * Slice 2 keeps the own-scope-to-overflow fallback that is the framework's actual reachability
     * guarantee, so nothing this slice does can strand an action — which means such a rule could only
     * ever fire on configurations that were already unreachable before it. It lands in slice 3, where
     * the fallback retires and `menuLocation` starts placing things, and where "reachable" is therefore
     * checkable. A publish rule that cannot fail for the reason it was written reads to the next author
     * as a guarantee.
     */
    private static void checkPlacement(final JsonNode action, final String base, final Site site,
            final BiConsumer<String, String> err) {
        final JsonNode toolbars = action.path("toolbars");
        if (!site.schema19()) {
            return;
        }
        final String name = action.path("name").asText("");
        // The GENERAL identifier rule. A pin entry is `action:` + the §7 wire id, so a name carrying
        // `:`, `/` or `#` cannot be spelled — and an unspellable name silently drops out of the pin
        // list, the server action index and the §7 frames alike, with no diagnostic anywhere.
        if (!name.isEmpty() && !ACTION_NAME_ID.matcher(name).matches()) {
            err.accept(base + "/name", "an action name must be a namespaced identifier from "
                    + "metadataVersion 1.9 (it is spelled as a scope-qualified wire id): " + name);
        }
        if (action.has("primary")) {
            err.accept(base + "/primary", "'primary' was removed at metadataVersion 1.9 — declare "
                    + "toolbar membership with 'toolbars' (ADR-0029 §6)");
        }
        final String placement = action.path("placement").asText(null);
        if (placement != null && TOOLBAR_PLACEMENTS.contains(placement)) {
            err.accept(base + "/placement", "placement '" + placement + "' was removed at "
                    + "metadataVersion 1.9 — declare toolbar membership with 'toolbars' (ADR-0029 §6)");
        } else if (placement != null && !PLACEMENTS_1_9.contains(placement)) {
            err.accept(base + "/placement", "unknown placement '" + placement + "' (expected one of "
                    + new TreeSet<>(PLACEMENTS_1_9) + ")");
        }
        checkRowInlineIcon(action, base, site, placement, err);
        checkToolbars(toolbars, base, site, err);
    }

    /**
     * A `row-inline` action must declare an `icon` from metadataVersion 1.10 (#158).
     *
     * <p>The row surface is icon-only by design — a row is short, and every affordance carries its
     * label as its accessible name and its tooltip. But the affordance falls back to TEXT when there
     * is no icon, into a column sized for a glyph, so the label renders CLIPPED: "Kill" became "Ki…".
     * Sizing the column to fit was the alternative and it is worse — a row of text buttons eats the
     * grid width the row exists to show.
     *
     * <p>So the constraint is stated where the action is authored rather than resolved at render. It
     * is gated at 1.10 because a new requirement is not additive: applying it at 1.9 would change what
     * a document already published against 1.9 means.
     */
    private static void checkRowInlineIcon(final JsonNode action, final String base, final Site site,
            final String placement, final BiConsumer<String, String> err) {
        if (!site.schema110() || !"row-inline".equals(placement)) {
            return;
        }
        // `resolvesToIcon`, not an emptiness test on the text: an icon is EITHER a registry name or
        // an `{ asset }` ref (ADR-0026), and `asText("")` reads an object node as blank — so a
        // hand-rolled check here rejected `icon: { asset: "icons/kill.svg" }`, which every other icon
        // path accepts. One predicate for "is this an icon", or this rule and the rest of validation
        // disagree about what an icon is. Found in MR review.
        if (!resolvesToIcon(action.path("icon"))) {
            err.accept(base + "/icon", "a 'row-inline' action must declare an 'icon' from "
                    + "metadataVersion 1.10: the row surface is icon-only, and an action without one "
                    + "renders its label clipped (#158)");
        }
    }

    /**
     * The `toolbars` map: container -> "pinned" | "available" (ADR-0029 §6).
     *
     * <p>The scope rule is one comparison. A container may be named when it sits at or BELOW the
     * action's own scope, which is what lets a panel-scope action reach every view toolbar beneath it —
     * the capability the retired inherited `placement: "toolbar"` had. It also gives row scope its
     * answer for free: ROW is deeper than every container, so a row action can name none of them, with
     * no special case to forget.
     */
    private static void checkToolbars(final JsonNode toolbars, final String base, final Site site,
            final BiConsumer<String, String> err) {
        if (toolbars.isMissingNode() || toolbars.isNull()) {
            return;
        }
        if (!toolbars.isObject()) {
            err.accept(base + "/toolbars", "toolbars must be an object of container -> "
                    + new TreeSet<>(TOOLBAR_STATES));
            return;
        }
        final Iterator<String> containers = toolbars.fieldNames();
        while (containers.hasNext()) {
            final String container = containers.next();
            final String at = base + "/toolbars/" + container;
            final Integer depth = TOOLBAR_CONTAINERS.get(container);
            if (depth == null) {
                err.accept(at, "unknown toolbar container '" + container + "' (expected one of "
                        + new TreeSet<>(TOOLBAR_CONTAINERS.keySet()) + ")");
                continue;
            }
            final String state = toolbars.path(container).asText(null);
            if (state == null || !TOOLBAR_STATES.contains(state)) {
                err.accept(at, "toolbar membership must be one of " + new TreeSet<>(TOOLBAR_STATES));
                continue;
            }
            if (depth < site.depth()) {
                err.accept(at, "an action declared at " + site.scope() + " scope cannot surface in '"
                        + container + "', which is above it — its context does not exist there");
                continue;
            }
            // A view-scope action beneath a view with no declared `id` cannot be spelled as a wire id,
            // so the pin it is asking for could never be stored. Publish is where that has to be said:
            // the client withholds the id silently, which is right at runtime and useless to an author.
            if ((site.scope() == Scope.VIEW || site.scope() == Scope.ROW) && site.viewId() == null) {
                err.accept(at, "an action under a view that declares no 'id' cannot be pinned — "
                        + "give the view an explicit id");
            }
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
     *
     * @param action the action node that may carry the guard
     * @param field  the guard's field name, {@code enabledWhen} or {@code visibleWhen}
     * @param base   the action's JSON-pointer path; the error is reported at {@code base/field}
     * @param err    receives each violation as (JSON-pointer path, message)
     */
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
