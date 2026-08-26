package com.soliscode.webui.metadata;

import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The publish rules for {@code chrome.*.pins} — the per-container pin lists of ADR-0023 §1 and
 * ADR-0029 §6.
 *
 * <p>Its own class for the reason {@link ActionControls} is: {@code MetadataValidator} sits eleven lines
 * under the 2000-line Checkstyle cap, and slice 3 still owes it menu rules. Splitting a cohesive group
 * of rules out under that pressure is what the cap is for.
 */
final class ChromePins {

    /**
     * The reserved namespace a settings id may not enter from metadataVersion 1.9.
     *
     * <p>ADR-0029 §6 stores actions and settings items in ONE ordered pin list, distinguished by this
     * prefix, and asserts that "the two namespaces cannot collide". They can: a settings {@code id} is
     * checked only for non-blankness and the framework prefixes, so an app could declare a setting named
     * exactly like a pin entry and make one stored string mean two things. The assertion is only true
     * once something enforces it.
     */
    static final String ACTION_PIN_PREFIX = "action:";

    /** The only container whose pins an app may declare: the others hold actions, via `toolbars`. */
    private static final String PINNABLE_CONTAINER = "topbar";

    private ChromePins() {
    }

    /**
     * A {@code pins} key on any container but {@code topbar} (ADR-0029 §6).
     *
     * <p>Unknown chrome subfields are deliberately tolerated, which is right for forward-compatibility
     * and wrong here: {@code chrome.view-toolbar.pins} would publish clean, be silently ignored, and
     * leave its author believing the app ships a default view-toolbar pin list. Those defaults come from
     * each action's own {@code toolbars} declaration, and the error says so.
     */
    static void checkContainerPins(final JsonNode chrome, final Set<String> containers,
            final boolean schema19, final BiConsumer<String, String> err) {
        if (!schema19 || !chrome.isObject()) {
            return;
        }
        for (final String container : containers) {
            if (!PINNABLE_CONTAINER.equals(container) && chrome.path(container).has("pins")) {
                err.accept("/chrome/" + container + "/pins", "only '" + PINNABLE_CONTAINER
                        + "' declares a pin list; a toolbar's defaults come from each action's "
                        + "'toolbars' declaration (ADR-0029 §6)");
            }
        }
    }

    /** The reserved-namespace half: a settings id may not impersonate an action pin entry. */
    static void checkSettingId(final String id, final String base, final boolean schema19,
            final BiConsumer<String, String> err) {
        if (schema19 && id.startsWith(ACTION_PIN_PREFIX)) {
            err.accept(base, "setting id namespace '" + ACTION_PIN_PREFIX
                    + "*' is reserved for pinned actions (ADR-0029 §6)");
        }
    }

    /**
     * {@code chrome.topbar.pins} (ADR-0023): the app's DEFAULT topbar pin list, validated (and honored by
     * the client) only from metadataVersion 1.2 — in older documents the field is IGNORED here (unknown
     * chrome subfields stay tolerated) and by the interpreter. Entries must be strings referencing either
     * an app-declared setting whose scopes include {@code global} (the compact surface reads/writes the
     * global value — an app-only setting could never honor a pinned write) or a framework-pinnable id.
     * What publish guarantees is reference existence only; compact renderability is a client capability
     * (the runtime skip is the documented contract for a valid-but-unpinnable id).
     *
     * <p>From 1.9 the same list also carries {@code action:}-prefixed entries, checked against the set
     * of actions that declared {@code toolbars.topbar} at or above top-bar scope — collected while the
     * actions themselves were validated, since only that pass knows each action's scope.
     */
    static void checkTopbarPins(final JsonNode chrome, final JsonNode settings, final boolean schema12,
            final Set<String> clientTypes, final Set<String> clientScopes,
            final Set<String> frameworkIds, final Set<String> pinnableActions,
            final BiConsumer<String, String> err) {
        final JsonNode pins = chrome.path("topbar").path("pins");
        if (!schema12 || pins.isMissingNode() || pins.isNull()) {
            return;
        }
        if (!pins.isArray()) {
            err.accept("/chrome/topbar/pins", "pins must be an array of setting ids");
            return;
        }
        final Set<String> globalAppIds = indexPinnableSettings(settings, clientTypes, clientScopes);
        for (int i = 0; i < pins.size(); i++) {
            final JsonNode entry = pins.get(i);
            final String pbase = "/chrome/topbar/pins/" + i;
            if (!entry.isTextual() || entry.asText().isBlank()) {
                err.accept(pbase, "pin must be a non-empty setting id string");
                continue;
            }
            final String id = entry.asText();
            if (id.startsWith(ACTION_PIN_PREFIX)) {
                // An action entry must name an action that DECLARED `toolbars.topbar`. Accepting any
                // `action:` string was a hole: the list may name an action at any scope, so a panel
                // action could be pinned into the top bar, publish clean, and then be rendered and
                // INVOKED there with app-only context — bypassing the container/scope rule every other
                // surface enforces. The client also fails closed, but a document that publishes and is
                // silently skipped is the failure a publish check exists to prevent.
                if (!pinnableActions.contains(id)) {
                    err.accept(pbase, "pin '" + id + "' does not name an action declaring "
                            + "'toolbars.topbar' at or above top-bar scope");
                }
                continue;
            }
            if (!globalAppIds.contains(id) && !frameworkIds.contains(id)) {
                err.accept(pbase, "pin '" + id + "' is not an app setting with global scope"
                        + " or a framework-pinnable id " + new TreeSet<>(frameworkIds));
            }
        }
    }

    /**
     * Settings that SURVIVE client interpretation (a non-blank NUL-free id, a known type, at least one
     * valid scope) AND include {@code global} — a pin to anything else is dead chrome even though the
     * entry exists in the document.
     */
    private static Set<String> indexPinnableSettings(final JsonNode settings,
            final Set<String> clientTypes, final Set<String> clientScopes) {
        final Set<String> globalAppIds = new HashSet<>();
        if (!settings.isArray()) {
            return globalAppIds;
        }
        for (final JsonNode setting : settings) {
            final String sid = setting.path("id").asText("");
            if (sid.isBlank() || sid.indexOf(0) >= 0
                    || !clientTypes.contains(setting.path("type").asText(""))) {
                continue;
            }
            final JsonNode scopes = setting.path("scopes");
            boolean anyValid = false;
            boolean hasGlobal = false;
            if (scopes.isArray()) {
                for (final JsonNode scope : scopes) {
                    final String token = scope.asText("");
                    anyValid |= clientScopes.contains(token);
                    hasGlobal |= "global".equals(token);
                }
            }
            if (anyValid && hasGlobal) {
                globalAppIds.add(sid);
            }
        }
        return globalAppIds;
    }
}
