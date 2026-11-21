/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The 1.24 keys of ADR-0049 (#282): {@code defaultWorkspace} (a user's first-run panels and links),
 * {@code chrome.eventLog} (the framework's panel-event log, role-gated), and the one conflict between them
 * and an app's own panel id. Its own class because the validator sits at Checkstyle's file
 * length; it reads only the document root, so it needs nothing of the validator's context.
 */
final class FirstRun {

    /** The most first-run panels a document may name. */
    static final int MAX_PANELS = 16;
    /** The framework's event-log panel id (client `event-log-view.ts` EVENT_LOG_PANEL_ID). */
    static final String EVENT_LOG_PANEL_ID = "chrome.event-log";
    /** View types the shell never wires for linking (panel-link-types.ts UNWIRED_VIEW_TYPES). */
    static final Set<String> UNWIRED_VIEW_TYPES = Set.of("form");
    /** The framework's context-type namespace; the client drops a rule of a reserved type. */
    static final String RESERVED_CONTEXT_PREFIX = "chrome.";
    /** The most layout nodes walked per panel: the validator's own bound (MAX_LAYOUT_NODES); a layout past
     *  it is refused at publish anyway, so this only stops a hostile document from costing more here. */
    static final int MAX_NODES = 256;
    private static final int MAX_DEPTH = 64;

    private FirstRun() { }

    static void check(final JsonNode root, final String version, final BiConsumer<String, String> err) {
        final boolean v124 = !MetadataVersions.below(version, 1, 24);
        final JsonNode workspace = root.path("defaultWorkspace");
        final JsonNode eventLog = root.path("chrome").path("eventLog");
        if (!v124) {
            // Below 1.24 both keys are IGNORED, as they always were (nothing read them, and unknown chrome
            // keys are ignored): an unchanged older document keeps publishing. An app panel may still be
            // called chrome.event-log there (it wins, as before).
            return;
        }
        final Map<String, JsonNode> panels = panelsById(root);
        // Asking for the log while declaring a panel with ITS id would let the app's panel silently shadow
        // it (withEventLog keeps the app's). Refused only in that combination, a rule on the NEW key, so
        // 1.24 stays additive: a document with such a panel and no chrome.eventLog is unaffected.
        if (!eventLog.isMissingNode() && panels.containsKey(EVENT_LOG_PANEL_ID)) {
            err.accept("/chrome/eventLog", "chrome.eventLog conflicts with the app's own panel '"
                    + EVENT_LOG_PANEL_ID + "': rename the panel, or drop the key");
        }
        if (!workspace.isMissingNode()) {
            workspace(workspace, panels, err);
        }
        if (!eventLog.isMissingNode()) {
            eventLog(eventLog, err);
        }
    }

    private static void workspace(final JsonNode node, final Map<String, JsonNode> panels,
            final BiConsumer<String, String> err) {
        if (!node.isObject()) {
            err.accept("/defaultWorkspace", "defaultWorkspace must be an object { panels, links }");
            return;
        }
        node.fieldNames().forEachRemaining(key -> {
            if (!"panels".equals(key) && !"links".equals(key)) {
                err.accept("/defaultWorkspace/" + key, "unknown key '" + key + "'");
            }
        });
        final Set<String> opened = new LinkedHashSet<>();
        final JsonNode list = node.path("panels");
        if (!list.isMissingNode()) {
            if (!list.isArray()) {
                err.accept("/defaultWorkspace/panels", "panels must be an array of panel ids");
            } else {
                if (list.size() > MAX_PANELS) {
                    err.accept("/defaultWorkspace/panels", "at most " + MAX_PANELS + " first-run panels");
                }
                for (int i = 0; i < list.size(); i++) {
                    final String path = "/defaultWorkspace/panels/" + i;
                    final JsonNode entry = list.get(i);
                    if (!entry.isTextual()) {
                        err.accept(path, "a first-run panel must be a panel id string");
                    } else if (!panels.containsKey(entry.asText())) {
                        err.accept(path, "unknown panel: " + entry.asText());
                    } else if (!opened.add(entry.asText())) {
                        err.accept(path, "duplicate first-run panel: " + entry.asText());
                    }
                }
            }
        }
        final JsonNode links = node.path("links");
        if (!links.isMissingNode()) {
            links(links, opened, panels, err);
        }
    }

    private static void links(final JsonNode links, final Set<String> opened, final Map<String, JsonNode> panels,
            final BiConsumer<String, String> err) {
        if (!links.isObject()) {
            err.accept("/defaultWorkspace/links", "links must be an object { sink: [source, …] }");
            return;
        }
        // Each panel's emit and consume sets are computed ONCE per check (code review of !491): recomputing
        // them per link pair made a fanned layout times many links quadratic (measured 22 s on 5 MB).
        final Map<String, Set<String>> memo = new HashMap<>();
        links.properties().forEach(entry -> {
            final String sink = entry.getKey();
            final String base = "/defaultWorkspace/links/" + sink;
            if (!opened.contains(sink)) {
                err.accept(base, "link sink '" + sink + "' is not a first-run panel");
            }
            if (!entry.getValue().isArray()) {
                err.accept(base, "a sink's sources must be an array of panel ids");
                return;
            }
            final Set<String> seen = new HashSet<>();
            for (int i = 0; i < entry.getValue().size(); i++) {
                final JsonNode source = entry.getValue().get(i);
                final String path = base + "/" + i;
                if (!source.isTextual()) {
                    err.accept(path, "a link source must be a panel id string");
                    continue;
                }
                final String id = source.asText();
                if (!opened.contains(id)) {
                    err.accept(path, "link source '" + id + "' is not a first-run panel");
                } else if (id.equals(sink)) {
                    err.accept(path, "a panel cannot follow itself");
                } else if (!seen.add(id)) {
                    err.accept(path, "duplicate link source: " + id);
                } else if (opened.size() <= MAX_PANELS && opened.contains(sink)
                        && !carries(id, sink, panels, memo)) {
                    // Only within the panel cap (refused above past it): uncapped, every (sink, source) pair
                    // costs a scan of the sink's consume set, quadratic in the document (#315 review).

                    // The link picker's verdict (link-candidates.ts inertReasonFor), on the declared linking.
                    err.accept(path, "'" + id + "' emits nothing '" + sink + "' consumes: the link would carry"
                            + " nothing");
                }
            }
        });
    }

    private static void eventLog(final JsonNode node, final BiConsumer<String, String> err) {
        if (!node.isObject()) {
            err.accept("/chrome/eventLog", "chrome.eventLog must be an object ({} or { requiredRoles })");
            return;
        }
        node.fieldNames().forEachRemaining(key -> {
            if (!"requiredRoles".equals(key)) {
                err.accept("/chrome/eventLog/" + key, "unknown key '" + key + "'");
            }
        });
        RequiredRoles.check("/chrome/eventLog", node, err);
    }

    /**
     * Whether the source emits a context type the sink consumes (both from their views' declared linking).
     * Both are first-run panels, and {@link #workspace} opens only an id {@code panels} holds.
     */
    private static boolean carries(final String source, final String sink, final Map<String, JsonNode> panels,
            final Map<String, Set<String>> memo) {
        final Set<String> emits = memo.computeIfAbsent("e:" + source, k -> types(Objects.requireNonNull(
                panels.get(source), "a first-run panel is one the document declares"), "emits"));
        final Set<String> consumes = memo.computeIfAbsent("c:" + sink, k -> types(Objects.requireNonNull(
                panels.get(sink), "a first-run panel is one the document declares"), "consumes"));
        for (final String type : consumes) {
            if (emits.contains(type)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> types(final JsonNode panel, final String kind) {
        final Set<String> out = new HashSet<>();
        views(panel, view -> {
            // A form view is never wired for linking (app-shell.tsx mountViewContent: tables, charts,
            // records and pack views are), so its declared rules carry nothing (Codex review of !491).
            // ...except, for its consumes, a form that edits a row: its `parameter` reaction writes the scope
            // it loads (1.34, ADR-0055 D7), as a record view's does. It emits nothing. The structural test is
            // enough because publish refuses every other shape (FormViews, ViewParams: below 1.34, a blank
            // table, empty params or load), so on an accepted document it agrees with the client's
            // `form.load && !invalidRowBinding`; relaxing one of those refusals means revisiting this.
            final boolean editsRow = "consumes".equals(kind) && view.path("params").isObject()
                    && view.path("config").path("load").isObject();
            if (UNWIRED_VIEW_TYPES.contains(view.path("type").asText("")) && !editsRow) {
                return;
            }
            view.path("linking").path(kind).forEach(rule -> {
                if (clientKeeps(rule)) {
                    out.add(rule.path("type").asText());
                }
            });
        });
        return out;
    }

    /**
     * Whether the CLIENT keeps this link rule (interpreter.ts {@code interpretLinking}), so the usefulness
     * verdict here is the link picker's on the rules it actually has (design round 6). Publish accepts more
     * than the client keeps: {@code LinkRules} reads a {@code fields} value with Jackson's coercing
     * {@code asText}, so {@code "sym": 1} publishes while the client drops the rule. Counting such a rule
     * would accept a first-run link that carries nothing. Tightening {@code LinkRules} itself would refuse
     * documents that publish today; this is a rule on the new key only.
     */
    private static boolean clientKeeps(final JsonNode rule) {
        final String type = rule.path("type").isTextual() ? rule.path("type").asText() : "";
        if (type.isEmpty() || type.startsWith(RESERVED_CONTEXT_PREFIX)) {
            return false;
        }
        for (final JsonNode value : rule.path("fields")) {
            if (value.isTextual() && !value.asText().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Every view of a panel: its single `view`, or each leaf of its `layout` tree. */
    private static void views(final JsonNode panel, final Consumer<JsonNode> each) {
        if (panel.path("view").isObject()) {
            each.accept(panel.path("view"));
        }
        layout(panel.path("layout"), each, 0, new int[] {0});
    }

    /** A layout node is a leaf (`view`) or a split (`children`, each a layout node). Bounded the way
     *  MetadataValidator.validateLayout is: every node is counted BEFORE its shape is checked, and false
     *  once the budget is spent, so every caller stops at once (#315). The validator refuses a panel past
     *  the same budget, so on a publishable document this never cuts a view; it only bounds the work a
     *  hostile one costs. */
    static boolean layout(final JsonNode node, final Consumer<JsonNode> each, final int depth,
            final int[] nodes) {
        if (++nodes[0] > MAX_NODES) {
            return false;
        }
        if (!node.isObject() || depth > MAX_DEPTH) {
            return true;
        }
        // The validator's and the client's rule (MetadataValidator.validateLayout, interpreter.ts): a node
        // with `children` is a SPLIT and only its children count; a stray `view` on it is never read, so
        // it must not make a link look useful here either (design round 5).
        if (node.path("children").isArray()) {
            for (final JsonNode child : node.path("children")) {
                if (!layout(child, each, depth + 1, nodes)) {
                    return false; // the budget is spent: abort the whole traversal
                }
            }
        } else if (node.path("view").isObject()) {
            each.accept(node.path("view"));
        }
        return true;
    }

    private static Map<String, JsonNode> panelsById(final JsonNode root) {
        final Map<String, JsonNode> out = new HashMap<>();
        for (final JsonNode panel : root.path("panels")) {
            if (panel.path("id").isTextual()) {
                out.putIfAbsent(panel.path("id").asText(), panel);
            }
        }
        return out;
    }
}
