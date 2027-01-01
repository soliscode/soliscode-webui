/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The publish rules for an action's menu placement (ADR-0029 §5 / §5b, #148 slice 3).
 *
 * <p>Its own class for the reason {@link ChromePins} is: {@code MetadataValidator} sits under a
 * 2000-line Checkstyle cap with about seventy lines of headroom, and a cohesive group of rules is
 * exactly what the cap is meant to push out.
 *
 * <p><strong>{@code menuLocation} is position, never text.</strong> {@code label} is the string a user
 * reads on every surface; the path's leaf is an identity and ordering key. ADR-0019's own row example
 * had them disagreeing, which is how a field ends up with two spellings and a renderer that ignores one.
 */
final class ActionMenus {

    /** The separator between path segments. A segment may not contain it, and there is no escape. */
    private static final char SEPARATOR = '/';

    /**
     * What counts as blank in a menu segment — written out as codepoints rather than delegated to
     * {@code String.isBlank()}, because the two languages do NOT agree and this rule has to.
     *
     * <p>Measured, not assumed: {@code "\u00A0".isBlank()} is <strong>false</strong> in Java and
     * {@code "\u00A0".trim() === ""} is <strong>true</strong> in JavaScript. Same for U+2007, U+202F
     * and U+FEFF. Delegating would have let {@code "A/\u00A0/B"} publish here and be rejected by the
     * client, so the action's menu entry would vanish with no diagnostic anywhere — the exact
     * "publishes clean, renders nothing" this slice exists to remove, introduced by its own grammar.
     *
     * <p>The set is the union of both languages' notions <strong>plus U+0085 (NEL)</strong>, which
     * neither calls blank and which renders as nothing — included deliberately, and called out because
     * "the union" was the claim until a review checked it codepoint by codepoint.
     */
    private static final Pattern BLANK_SEGMENT = Pattern.compile(
            "^[\\u0009-\\u000D\\u001C-\\u0020\\u0085\\u00A0\\u1680\\u2000-\\u200A"
                    + "\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]*$");

    /** The same class, for trimming a segment once it is known not to be blank. */
    private static final Pattern EDGE_BLANK = Pattern.compile(
            "^[\\u0009-\\u000D\\u001C-\\u0020\\u0085\\u00A0\\u1680\\u2000-\\u200A"
                    + "\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+"
                    + "|[\\u0009-\\u000D\\u001C-\\u0020\\u0085\\u00A0\\u1680"
                    + "\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+$");

    /**
     * How deep a menu path may nest. Generous against any real menu and the thing that keeps "no
     * escaping" honest: without a cap, a pathological path is the only way a `/`-free segment rule can
     * be worked around.
     */
    private static final int MAX_DEPTH = 4;

    /** The placements that survive 1.9. {@code menu} is retired — see {@link #checkPlacement}. */
    private static final Set<String> PLACEMENTS_1_9 = Set.of("context", "row-inline");

    private ActionMenus() {
    }

    /**
     * Split a menu path into its segments, or return null when the path is malformed.
     *
     * <p>Shared with the caller that reports the error so the grammar has ONE implementation per side,
     * and the blank rule is spelled in codepoints ({@link #BLANK_SEGMENT}) rather than delegated — see
     * that field for the measurements, and #141 for the last time "whitespace" meant two things.
     */
    static @Nullable List<String> segments(final String path) {
        if (path.isEmpty() || path.charAt(0) == SEPARATOR
                || path.charAt(path.length() - 1) == SEPARATOR) {
            return null;
        }
        final List<String> out = new ArrayList<>();
        for (final String segment : path.split(String.valueOf(SEPARATOR), -1)) {
            if (BLANK_SEGMENT.matcher(segment).matches()) {
                return null;
            }
            out.add(EDGE_BLANK.matcher(segment).replaceAll(""));
        }
        return out.size() > MAX_DEPTH ? null : out;
    }

    /**
     * {@code menuLocation} + {@code menuGroup} + {@code menuOrder} for one action (ADR-0029 §5).
     *
     * <p>Nothing here fires below 1.9. From 1.9 the field is REQUIRED, because a surface's menu is what
     * makes every action reachable — the reachability rule slice 2 deferred is not a separate check,
     * it is this one.
     *
     * @return the action's resolved path segments, or null when it declared none or a malformed one —
     *     the caller collects them to detect a branch/leaf collision across the surface.
     */
    static @Nullable List<String> check(final JsonNode action, final String base, final ActionControls.Site site,
            final BiConsumer<String, String> err) {
        checkPlacement(action, base, site, err);
        checkBulkMode(action, base, site, err);
        final JsonNode node = action.path("menuLocation");
        if (!site.schema19()) {
            return null;
        }
        if (node.isMissingNode() || node.isNull()) {
            err.accept(base + "/menuLocation", "'menuLocation' is required from metadataVersion 1.9: "
                    + "it is what puts an action in its surface's menu (ADR-0029 §5)");
            return null;
        }
        if (!node.isTextual()) {
            err.accept(base + "/menuLocation", "'menuLocation' must be a string");
            return null;
        }
        final List<String> parts = segments(node.asText());
        if (parts == null) {
            err.accept(base + "/menuLocation", "'menuLocation' must be a '" + SEPARATOR
                    + "'-separated path of at most " + MAX_DEPTH + " non-blank segments, with no "
                    + "leading, trailing or empty segment: " + node.asText());
            return null;
        }
        // A row context menu is flat, so a path there would describe a tree the surface cannot draw.
        if (site.scope() == ActionControls.Scope.ROW && parts.size() != 1) {
            err.accept(base + "/menuLocation", "a row action's 'menuLocation' is a single segment — "
                    + "a row context menu is flat (ADR-0029 §5): " + node.asText());
            return null;
        }
        checkGroupAndOrder(action, base, err);
        return parts;
    }

    /** {@code menuGroup} is a sort key, {@code menuOrder} an integer within it; both optional. */
    private static void checkGroupAndOrder(final JsonNode action, final String base,
            final BiConsumer<String, String> err) {
        final JsonNode group = action.path("menuGroup");
        if (!group.isMissingNode() && !group.isNull()
                && (!group.isTextual() || group.asText().isBlank())) {
            err.accept(base + "/menuGroup", "'menuGroup' must be a non-blank string");
        }
        final JsonNode order = action.path("menuOrder");
        if (!order.isMissingNode() && !order.isNull() && !order.isIntegralNumber()) {
            err.accept(base + "/menuOrder", "'menuOrder' must be an integer");
        }
    }

    /**
     * {@code placement: "menu"} is retired at 1.9 (ADR-0029 §5 as gated).
     *
     * <p>Every member of a surface is in that surface's menu from 1.9, so the value describes the
     * default rather than a choice — and a field that means nothing is the kind this ADR keeps
     * deleting. What survives names only ADDITIONAL surfaces: {@code row-inline} adds the inline cell,
     * {@code context} adds an inherited action to the row menu.
     */
    private static void checkPlacement(final JsonNode action, final String base,
            final ActionControls.Site site, final BiConsumer<String, String> err) {
        if (!site.schema19()) {
            return;
        }
        final String placement = action.path("placement").asText(null);
        if ("menu".equals(placement)) {
            err.accept(base + "/placement", "placement 'menu' was removed at metadataVersion 1.9 — "
                    + "every action is in its surface's menu, so 'placement' now names only the "
                    + "additional surfaces " + new java.util.TreeSet<>(PLACEMENTS_1_9)
                    + " (ADR-0029 §5)");
        }
    }

    /**
     * {@code bulk: "per-row"} requires an explicit {@code mode: "submit"} at 1.9 (ADR-0029 §9b).
     *
     * <p>Per-row fans out N commands and opens no form, so {@code "form"} was always a misdescription;
     * §9b kept the spelling because fixing it breaks a published document, and 1.9 is where it breaks.
     */
    private static void checkBulkMode(final JsonNode action, final String base,
            final ActionControls.Site site, final BiConsumer<String, String> err) {
        if (!site.schema19()) {
            return;
        }
        final JsonNode target = action.path("target");
        if (!"per-row".equals(target.path("bulk").asText(null))) {
            return;
        }
        if (!"submit".equals(target.path("mode").asText(null))) {
            err.accept(base + "/target/mode", "a 'per-row' bulk action requires mode 'submit' from "
                    + "metadataVersion 1.9 — it fans out commands and opens no form (ADR-0029 §9b)");
        }
    }

    /**
     * One action's menu placement, remembered until every surface is known.
     *
     * <p>Collisions and row flatness are properties of a RENDERED SURFACE, not of a declared
     * {@code actions[]} list, and the two are not the same set: a view toolbar's menu holds its own
     * view actions plus every inherited action that opted in through {@code toolbars}, and a row menu
     * holds its row actions plus every inherited action placed {@code context}. Checking a list at a
     * time therefore misses exactly the collisions that involve two different scopes — which is most of
     * them, since a path an author repeats is most easily repeated one scope up.
     *
     * <p>{@code path} is null when the action declared no menu path or a malformed one (reported), and
     * {@code placement} when it declared none.
     */
    record Entry(ActionControls.Scope scope, @Nullable String panelId, @Nullable String viewId,
            @Nullable List<String> path, JsonNode toolbars, @Nullable String placement, String base) {
    }

    /** Accumulates entries and the set of views, so surfaces can be derived once the document is read. */
    static final class Surfaces {

        private final List<Entry> entries = new ArrayList<>();
        private final List<String[]> views = new ArrayList<>();

        void add(final Entry entry) {
            entries.add(entry);
        }

        /** Every leaf view, registered as the validator walks the layout — a view with no actions of
         *  its own still hosts inherited ones, so it is still a surface that can collide. */
        void view(final String panelId, final String viewId) {
            views.add(new String[] {panelId, viewId});
        }

        private boolean opts(final Entry e, final String container) {
            final String state = e.toolbars() == null ? null : e.toolbars().path(container).asText(null);
            return "pinned".equals(state) || "available".equals(state);
        }

        /** The menu-bar surface: every global action. */
        private List<Entry> bar() {
            return entries.stream().filter(e -> e.scope() == ActionControls.Scope.GLOBAL).toList();
        }

        private List<Entry> panelHeader(final String panelId) {
            return entries.stream()
                    .filter(e -> (e.scope() == ActionControls.Scope.PANEL && panelId.equals(e.panelId()))
                            || (e.scope() == ActionControls.Scope.GLOBAL && opts(e, "panel-header")))
                    .toList();
        }

        private List<Entry> viewToolbar(final String panelId, final String viewId) {
            return entries.stream()
                    .filter(e -> (e.scope() == ActionControls.Scope.VIEW && panelId.equals(e.panelId())
                                    && viewId.equals(e.viewId()))
                            || (e.scope() == ActionControls.Scope.PANEL && panelId.equals(e.panelId())
                                    && opts(e, "view-toolbar"))
                            || (e.scope() == ActionControls.Scope.GLOBAL && opts(e, "view-toolbar")))
                    .toList();
        }

        private List<Entry> rowMenu(final String panelId, final String viewId) {
            return entries.stream()
                    .filter(e -> (e.scope() == ActionControls.Scope.ROW && panelId.equals(e.panelId())
                                    && viewId.equals(e.viewId()))
                            || (e.scope() != ActionControls.Scope.ROW
                                    && "context".equals(e.placement())
                                    && reaches(e, panelId, viewId)))
                    .toList();
        }

        private boolean reaches(final Entry e, final String panelId, final String viewId) {
            return switch (e.scope()) {
                case GLOBAL -> true;
                case PANEL -> panelId.equals(e.panelId());
                case VIEW -> panelId.equals(e.panelId()) && viewId.equals(e.viewId());
                case ROW -> false;
            };
        }

        /** Run every surface's rules once the whole document has been read. */
        void check(final BiConsumer<String, String> err) {
            checkSurfaceCollisions(bar(), "/actions", err);
            final Set<String> panels = new HashSet<>();
            for (final String[] view : views) {
                panels.add(view[0]);
                checkSurfaceCollisions(viewToolbar(view[0], view[1]),
                        "/panels/" + view[0] + "/views/" + view[1], err);
                checkRowFlat(rowMenu(view[0], view[1]),
                        "/panels/" + view[0] + "/views/" + view[1], err);
            }
            for (final String panel : panels) {
                checkSurfaceCollisions(panelHeader(panel), "/panels/" + panel, err);
            }
        }
    }

    /**
     * A row menu is FLAT, so every action that reaches one needs a single-segment path — including the
     * inherited `placement: "context"` ones, whose own scope has nothing flat about it. Enforcing this
     * only where the action is declared let a view action with `menuLocation: "A/B"` publish and then
     * draw a submenu inside a menu that cannot nest.
     */
    private static void checkRowFlat(final List<Entry> members, final String surface,
            final BiConsumer<String, String> err) {
        for (final Entry member : members) {
            final List<String> path = member.path();
            if (path != null && path.size() != 1
                    && member.scope() != ActionControls.Scope.ROW) {
                err.accept(member.base() + "/menuLocation", "a 'context' action reaching the row menu of "
                        + surface + " needs a single-segment 'menuLocation' — a row context menu is flat "
                        + "(ADR-0029 §5)");
            }
        }
    }

    /** {@link #checkCollisions(List, String, BiConsumer)} over collected entries. */
    private static void checkSurfaceCollisions(final List<Entry> members, final String surface,
            final BiConsumer<String, String> err) {
        checkCollisions(members.stream().map(Entry::path).toList(), surface, err);
    }

    /**
     * A path that is both a leaf and a branch within one surface (ADR-0029 §5 as gated).
     *
     * <p>{@code "Order"} beside {@code "Order/Cancel"} asks the same node to be an item and a submenu.
     * Left undefined, each surface would guess and they would guess differently — the two-gate drift
     * this framework keeps having to remove. Identical FULL paths are legal: their labels differ, and
     * the tie-break orders them.
     */
    static void checkCollisions(final List<List<String>> paths, final String base,
            final BiConsumer<String, String> err) {
        final Set<String> leaves = new HashSet<>();
        final Set<String> branches = new HashSet<>();
        for (final List<String> parts : paths) {
            if (parts == null) {
                continue;
            }
            leaves.add(String.join(String.valueOf(SEPARATOR), parts));
            for (int i = 1; i < parts.size(); i++) {
                branches.add(String.join(String.valueOf(SEPARATOR), parts.subList(0, i)));
            }
        }
        for (final String leaf : leaves) {
            if (branches.contains(leaf)) {
                err.accept(base, "menu path '" + leaf + "' is both an item and a submenu in this "
                        + "surface — one of the two must move (ADR-0029 §5)");
            }
        }
    }
}
