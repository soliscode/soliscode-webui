/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.expr.ExprParseException;
import com.soliscode.webui.expr.ExprParser;

/**
 * A command param's {@code visibleWhen}, {@code requiredWhen} and {@code enabledWhen} (metadataVersion 1.34,
 * ADR-0055 D1/D4): the publish rules, which {@link CommandRules} runs for both gates, and the visibility order
 * the compile evaluates in (D2).
 *
 * <p>A rule is an action expression reading one root, {@code params}, and only as {@code params.<id>} of a
 * param of the same command. A blank rule is absent, as a blank action guard is.
 */
public final class ParamRules {

    /** The three rule keys, in the order they are checked. */
    public static final List<String> KEYS = List.of("visibleWhen", "requiredWhen", "enabledWhen");

    /** The one root a rule may read. */
    public static final String ROOT = "params";

    /** The first metadataVersion that reads a rule. */
    private static final int RULES_MINOR = 34;

    // Read as missing by both evaluators even as own keys (ADR-0055 D3), so a rule naming one would mean
    // something else on each side: refused outright.
    private static final Set<String> FORBIDDEN_MEMBERS = Set.of("__proto__", "constructor", "prototype");

    private ParamRules() { }

    /**
     * Whether {@code root}'s metadataVersion reads param rules (1.34+).
     *
     * @param root the whole Application Definition document
     * @return true from 1.34
     */
    static boolean apply(final JsonNode root) {
        return !MetadataVersions.below(root.path("metadataVersion").asText(""), 1, RULES_MINOR);
    }

    /**
     * A rule's source as both evaluators read it: JS-trimmed, and absent when blank or not a string.
     *
     * @param param one {@code params[]} entry
     * @param key one of {@link #KEYS}
     * @return the trimmed source, or null when the rule is absent
     */
    public static @Nullable String source(final JsonNode param, final String key) {
        final JsonNode value = param.get(key);
        if (value == null || !value.isTextual()) {
            return null;
        }
        final String trimmed = ExprParser.trim(value.asText());
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Report every rule violation in one command's params.
     *
     * @param commandId the command's id, for messages
     * @param params the command's {@code params} array
     * @param base the JSON pointer of the command
     * @param rulesApply whether the document is 1.34+
     * @param err receives each violation as (JSON-pointer path, message)
     */
    static void check(final String commandId, final JsonNode params, final String base, final boolean rulesApply,
            final BiConsumer<String, String> err) {
        final Set<String> ids = new LinkedHashSet<>();
        params.forEach(p -> ids.add(p.path("id").asText("")));
        for (int j = 0; j < params.size(); j++) {
            final JsonNode param = params.get(j);
            final String where = "command '" + commandId + "' param '" + param.path("id").asText("") + "'";
            final String pbase = base + "/params/" + j;
            for (final String key : KEYS) {
                rule(param, key, where, pbase, ids, rulesApply, err);
            }
            if (rulesApply && param.path("required").asBoolean(false) && source(param, "requiredWhen") != null) {
                err.accept(pbase + "/requiredWhen", where + " declares both 'required: true' and 'requiredWhen'");
            }
        }
        // An empty order means a cycle only when there were params to order: `"params": []` has none.
        if (rulesApply && !params.isEmpty() && visibilityOrder(params).isEmpty()) {
            err.accept(base + "/params", "command '" + commandId + "' has a cycle among its params' visibleWhen rules");
        }
    }

    private static void rule(final JsonNode param, final String key, final String where, final String pbase,
            final Set<String> ids, final boolean rulesApply, final BiConsumer<String, String> err) {
        final JsonNode value = param.get(key);
        if (value == null || value.isNull()) {
            return;
        }
        final String path = pbase + "/" + key;
        if (!rulesApply) {
            err.accept(path, where + " '" + key + "' requires metadataVersion 1.34 or later");
            return;
        }
        if (!value.isTextual()) {
            err.accept(path, where + " '" + key + "' must be a string");
            return;
        }
        final String src = source(param, key);
        if (src != null) {
            reads(src, where + " '" + key + "'", path, ids, err);
        }
    }

    /** A rule parses, reads only {@code params}, only as {@code params.<a param of the command>}. */
    private static void reads(final String src, final String where, final String path, final Set<String> ids,
            final BiConsumer<String, String> err) {
        try {
            ExprParser.check(src);
        } catch (final ExprParseException e) {
            err.accept(path, where + " does not parse: " + e.getMessage());
            return;
        }
        final Set<String> roots = new LinkedHashSet<>(ExprParser.rootsOf(src));
        roots.remove(ROOT);
        if (!roots.isEmpty()) {
            err.accept(path, where + " may read only 'params', not " + roots);
            return;
        }
        final Optional<Set<String>> members = ExprParser.membersOf(src, ROOT);
        if (members.isEmpty()) {
            err.accept(path, where + " must read params only as params.<id>");
            return;
        }
        for (final String member : members.get()) {
            if (FORBIDDEN_MEMBERS.contains(member)) {
                err.accept(path, where + " may not read params." + member);
            } else if (!ids.contains(member)) {
                err.accept(path, where + " reads unknown param '" + member + "'");
            }
        }
    }

    /**
     * The order visibility is decided in (ADR-0055 D2): a param's {@code visibleWhen} only after every param it
     * reads, ties in declaration order. A param with no {@code visibleWhen} is decided first, in declaration
     * order. A rule that does not parse, or reads params other than statically, reads nothing here: publish
     * refuses it, so the compile never sees one.
     *
     * @param params the command's {@code params} array
     * @return the param ids in evaluation order, or empty when the {@code visibleWhen} rules form a cycle
     */
    public static List<String> visibilityOrder(final JsonNode params) {
        final Map<String, Set<String>> pending = new LinkedHashMap<>();
        final List<String> order = new ArrayList<>();
        for (final JsonNode param : params) {
            final String id = param.path("id").asText("");
            final String src = source(param, "visibleWhen");
            if (src == null) {
                order.add(id);
            } else {
                pending.put(id, staticMembers(src));
            }
        }
        while (!pending.isEmpty()) {
            final String next = firstReady(pending, order);
            if (next == null) {
                return List.of();
            }
            pending.remove(next);
            order.add(next);
        }
        return List.copyOf(order);
    }

    private static @Nullable String firstReady(final Map<String, Set<String>> pending, final List<String> decided) {
        for (final Map.Entry<String, Set<String>> entry : pending.entrySet()) {
            // A dep is decided, or not a rule-bearing param at all; a self-reference is pending, so never ready.
            if (entry.getValue().stream().allMatch(d -> decided.contains(d) || !pending.containsKey(d))) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static Set<String> staticMembers(final String src) {
        if (!ExprParser.isValid(src)) {
            return Set.of();
        }
        return ExprParser.membersOf(src, ROOT).orElse(Set.of());
    }
}
