/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The publish rules for a consume rule's {@code onUnlink} (metadata 1.25, ADR-0050 D1, #314).
 *
 * <p>{@code "keep"} makes a followed panel go on showing its last scope when its links are cut, and the
 * client persists the values that scope was built from in the workspace (ADR-0050 D3). So the rules
 * refuse {@code keep} wherever it would be invisible or unpersistable:
 * <ul>
 *   <li>the value is {@code "keep"} or {@code "clear"};</li>
 *   <li>the key sits only on a {@code resubscribe} consume rule, never on an {@code emits} rule;</li>
 *   <li>{@code keep} sits only on a chart or pack view: a table ANDs the overlay into its own filter,
 *       where a kept one would be invisible and impossible to clear;</li>
 *   <li>the client's storage bounds that the metadata alone decides: 8 distinct context paths per
 *       (view, type), each at most 128 UTF-8 bytes, 4 kept types per view, 16 kept views per panel.</li>
 * </ul>
 *
 * <p>Below 1.25 the key is ignored, as it always was: an older document keeps publishing. Its own class
 * because {@code MetadataValidator} is at its Checkstyle file-length cap.
 */
final class UnlinkRules {

    static final String KEEP = "keep";
    static final String CLEAR = "clear";
    static final int MAX_PATHS_PER_TYPE = 8;
    static final int MAX_PATH_BYTES = 128;
    static final int MAX_TYPES_PER_VIEW = 4;
    static final int MAX_VIEWS_PER_PANEL = 16;

    /** Walk bounds: the validator reports an over-large layout itself; this must only not run away. */
    private static final int MAX_DEPTH = 64;
    private static final int MAX_NODES = 256;

    private UnlinkRules() {
    }

    static void check(final JsonNode root, final String version, final BiConsumer<String, String> err) {
        if (MetadataVersions.below(version, 1, 25)) {
            return; // ignored below 1.25, as it always was
        }
        final JsonNode panels = root.path("panels");
        // Indexed walks need an ARRAY: a non-empty object's get(int) is null. The validator reports the
        // wrong shape itself; this must report its own rules, never throw.
        if (!panels.isArray()) {
            return;
        }
        for (int i = 0; i < panels.size(); i++) {
            final JsonNode panel = panels.get(i);
            final String base = "/panels/" + i;
            final int[] keptViews = {0};
            if (panel.path("view").isObject()) {
                view(panel.path("view"), base + "/view", keptViews, err);
            }
            layout(panel.path("layout"), base + "/layout", keptViews, err, 0, new int[] {0});
            if (keptViews[0] > MAX_VIEWS_PER_PANEL) {
                err.accept(base, "a panel may have at most " + MAX_VIEWS_PER_PANEL
                        + " views with 'onUnlink: keep' rules (it has " + keptViews[0] + ")");
            }
        }
    }

    /** Walk a layout node; false once the node budget is spent, so every caller stops at once. */
    static boolean layout(final JsonNode node, final String base, final int[] keptViews,
            final BiConsumer<String, String> err, final int depth, final int[] nodes) {
        if (++nodes[0] > MAX_NODES) {
            return false; // the validator reports an over-large layout; this must not walk the rest
        }
        if (!node.isObject() || depth > MAX_DEPTH) {
            return true;
        }
        // A node with `children` is a split, and only its children count (MetadataValidator.validateLayout).
        if (node.path("children").isArray()) {
            final JsonNode children = node.path("children");
            for (int j = 0; j < children.size(); j++) {
                if (!layout(children.get(j), base + "/children/" + j, keptViews, err, depth + 1, nodes)) {
                    return false; // abort the whole traversal, as validateLayout does
                }
            }
        } else if (node.path("view").isObject()) {
            view(node.path("view"), base + "/view", keptViews, err);
        }
        return true;
    }

    private static void view(final JsonNode view, final String base, final int[] keptViews,
            final BiConsumer<String, String> err) {
        final JsonNode linking = view.path("linking");
        final JsonNode emits = linking.path("emits");
        for (int j = 0; emits.isArray() && j < emits.size(); j++) {
            if (emits.get(j).has("onUnlink")) {
                err.accept(base + "/linking/emits/" + j + "/onUnlink",
                        "'onUnlink' belongs on a consume rule, not an emit rule");
            }
        }
        final String type = view.path("type").asText("");
        final boolean keepable = "chart".equals(type) || type.indexOf('.') > 0; // a chart, or a pack view
        final Map<String, Set<String>> keptPaths = new LinkedHashMap<>();
        final JsonNode consumes = linking.path("consumes");
        for (int j = 0; consumes.isArray() && j < consumes.size(); j++) {
            final JsonNode rule = consumes.get(j);
            if (rule.has("onUnlink")) {
                consume(rule, base + "/linking/consumes/" + j + "/onUnlink", type, keepable, keptPaths, err);
            }
        }
        checkKeptLimits(keptPaths, base, err);
        if (!keptPaths.isEmpty()) {
            keptViews[0]++;
        }
    }

    /** A consume rule's {@code onUnlink}, recording a valid {@code keep} rule's paths in {@code keptPaths}. */
    private static void consume(final JsonNode rule, final String rbase, final String type, final boolean keepable,
            final Map<String, Set<String>> keptPaths, final BiConsumer<String, String> err) {
        final JsonNode value = rule.path("onUnlink");
        if (!value.isTextual() || !(KEEP.equals(value.asText()) || CLEAR.equals(value.asText()))) {
            err.accept(rbase, "onUnlink must be 'keep' or 'clear'");
            return;
        }
        if (!"resubscribe".equals(rule.path("reaction").asText(""))) {
            err.accept(rbase, "onUnlink is valid only on a 'resubscribe' rule");
            return;
        }
        if (!KEEP.equals(value.asText())) {
            return;
        }
        if (!keepable) {
            err.accept(rbase, "onUnlink 'keep' is valid only on a chart or pack view (a '" + type
                    + "' view would hide the kept scope in its own filter)");
            return;
        }
        final Set<String> paths = keptPaths.computeIfAbsent(rule.path("type").asText(""),
                k -> new LinkedHashSet<>());
        for (final JsonNode path : rule.path("fields")) {
            if (!path.isTextual() || path.asText().isEmpty()) {
                continue; // LinkRules refuses an empty mapping
            }
            if (path.asText().getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES) {
                err.accept(rbase, "a kept rule's context path may be at most " + MAX_PATH_BYTES
                        + " bytes: " + path.asText().substring(0, Math.min(32, path.asText().length())) + "…");
            }
            paths.add(path.asText());
        }
    }

    /** The per-view bounds on what its kept rules may read: paths per context type, and types. */
    private static void checkKeptLimits(final Map<String, Set<String>> keptPaths, final String base,
            final BiConsumer<String, String> err) {
        for (final Map.Entry<String, Set<String>> entry : keptPaths.entrySet()) {
            if (entry.getValue().size() > MAX_PATHS_PER_TYPE) {
                err.accept(base + "/linking/consumes", "a view's kept rules may read at most "
                        + MAX_PATHS_PER_TYPE + " context paths of one type ('" + entry.getKey() + "' reads "
                        + entry.getValue().size() + ")");
            }
        }
        if (keptPaths.size() > MAX_TYPES_PER_VIEW) {
            err.accept(base + "/linking/consumes", "a view may keep at most " + MAX_TYPES_PER_VIEW
                    + " context types (it keeps " + keptPaths.size() + ")");
        }
    }
}
