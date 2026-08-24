package com.soliscode.webui.metadata;

import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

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
        final boolean isToggle = "toggle".equals(control);
        final JsonNode icons = action.path("icons");
        final boolean hasIcons = !icons.isMissingNode() && !icons.isNull();
        final boolean hasIcon = !action.path("icon").isMissingNode() && !action.path("icon").isNull();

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
                if (icons.path("on").isMissingNode() || icons.path("off").isMissingNode()) {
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
        if (byWhen || byTable) {
            // Data-backed toggles are ADR-0029 slice 1b. Rejected rather than accepted-and-dropped:
            // the interpreter drops them today, and metadata that publishes but renders nothing is
            // precisely the divergence the shared vectors exist to prevent. Both sides lift this
            // together in 1b.
            err.accept(base + "/state", "data-backed toggle state ('when'/'table') is not supported yet");
            return true; // an error above; the target check still applies
        }
        final boolean hasTarget = !action.path("target").isMissingNode()
                && !action.path("target").isNull();
        if (hasTarget) {
            // Flipping the setting IS the action; a target would be a second, unreachable effect.
            err.accept(base + "/target", "a settings-backed toggle declares no 'target'");
        }
        if (scope == Scope.ROW) {
            // The settings cascade is global/app/panel/view — a row-scope toggle has no scope to
            // write to, so the write would have to land somewhere the author did not ask for.
            err.accept(base + "/state", "a settings-backed toggle is not valid at row scope");
        }
        // The one path with no target to check: a well-formed settings-backed toggle declares none.
        return false;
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
