/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.expr.ExprParseException;
import com.soliscode.webui.expr.ExprParser;

/**
 * A pack view's {@code commands} (metadataVersion 1.23, ADR-0048 D2, #299): each key a command intent the
 * view type declares, each value {@code { command, bind }} mapping that intent onto one of the document's
 * {@code commands[]}, binding the command's params with expressions over the one root {@code intent}.
 *
 * <p>It runs in the validator's context, beside {@link ViewBindings}, because only the context sees the
 * command catalog: {@code ViewBindings} receives the pack, the tables and the settings, not the commands.
 */
final class ViewCommandMappings {

    /** The one root a mapping's bind may read. */
    static final String ROOT = "intent";

    private ViewCommandMappings() { }

    /**
     * Check one view's {@code commands}.
     *
     * @param packType the view's pack type declaration, or null for a core view type (or an unknown one,
     *                 which {@link ViewBindings} reports)
     * @param isPack   whether the type is pack-qualified ({@code <packId>.<name>})
     * @param commands command id → its shape, every command in the document
     */
    static void check(final JsonNode view, final String base, final String version,
            final PackDeclaration.@Nullable ViewType packType, final boolean isPack,
            final Map<String, CommandShape> commands, final BiConsumer<String, String> err) {
        if (!view.has("commands")) {
            return;
        }
        final String at = base + "/commands";
        if (MetadataVersions.below(version, 1, 23)) {
            err.accept(at, "'commands' requires metadataVersion 1.23+");
            return;
        }
        if (!isPack) {
            err.accept(at, "'commands' is for pack view types; a core view sends through its own config");
            return;
        }
        if (packType == null) {
            return; // an unknown pack type: ViewBindings refuses the type itself
        }
        final JsonNode mappings = view.path("commands");
        if (!mappings.isObject()) {
            err.accept(at, "'commands' must be an object mapping an intent to { command, bind }");
            return;
        }
        for (final Map.Entry<String, JsonNode> entry : mappings.properties()) {
            final String path = at + "/" + entry.getKey();
            final PackDeclaration.Intent intent = packType.commands().get(entry.getKey());
            if (intent == null) {
                err.accept(path, "'" + entry.getKey() + "' is not a command intent of this view type");
                continue;
            }
            mapping(entry.getValue(), path, intent, commands, err);
        }
    }

    private static void mapping(final JsonNode node, final String path, final PackDeclaration.Intent intent,
            final Map<String, CommandShape> commands, final BiConsumer<String, String> err) {
        if (!node.isObject()) {
            err.accept(path, "a mapping must be an object { command, bind }");
            return;
        }
        node.fieldNames().forEachRemaining(key -> {
            if (!"command".equals(key) && !"bind".equals(key)) {
                err.accept(path + "/" + key, "unknown key '" + key + "'");
            }
        });
        final JsonNode commandNode = node.path("command");
        if (!commandNode.isTextual() || commandNode.asText().isEmpty()) {
            err.accept(path + "/command", "a mapping names a 'command'");
            return;
        }
        final String commandId = commandNode.asText();
        final CommandShape shape = commands.get(commandId);
        if (shape == null) {
            err.accept(path + "/command", "unknown command: " + commandId);
            return;
        }
        final JsonNode bind = node.path("bind");
        if (bind.isMissingNode()) {
            err.accept(path + "/bind", "a mapping binds its command's params ('bind')");
            return;
        }
        if (!CommandBinds.check(bind, path + "/bind", commandId, shape.params(), err)) {
            return;
        }
        checkBound(bind, path, intent, commandId, shape, err);
    }

    /**
     * A well-formed {@code bind}: each source reads only the intent's declared params, and every param
     * the command requires is bound, since a mapping has no form to supply one.
     */
    private static void checkBound(final JsonNode bind, final String path, final PackDeclaration.Intent intent,
            final String commandId, final CommandShape shape, final BiConsumer<String, String> err) {
        bind.properties().forEach(e -> {
            // Only a source that parses: one that does not was already refused by CommandBinds, and a
            // second complaint about a string nobody can read would mislead (code review of !490).
            if (e.getValue().isTextual() && parses(e.getValue().asText())) {
                reads(e.getValue().asText(), path + "/bind/" + e.getKey(), intent, err);
            }
        });
        for (final String required : shape.required()) {
            if (!bind.has(required)) {
                err.accept(path + "/bind", "required param '" + required + "' of command " + commandId
                        + " is not bound: a mapping has no form to supply it");
            }
        }
    }

    private static boolean parses(final String source) {
        try {
            ExprParser.check(source);
            return true;
        } catch (final ExprParseException e) {
            return false;
        }
    }

    /** A bind may read only {@code intent.<declared param>}: a typo is a publish error, not a dead click. */
    private static void reads(final String source, final String path, final PackDeclaration.Intent intent,
            final BiConsumer<String, String> err) {
        for (final String root : ExprParser.rootsOf(source)) {
            if (!ROOT.equals(root)) {
                err.accept(path, "a mapping's bind may read only '" + ROOT + "', not '" + root + "'");
            }
        }
        final Optional<Set<String>> members = ExprParser.membersOf(source, ROOT);
        if (members.isEmpty()) {
            err.accept(path, "a mapping's bind reads '" + ROOT + "' only as '" + ROOT + ".<param>'");
            return;
        }
        for (final String member : members.get()) {
            if (!intent.params().containsKey(member)) {
                err.accept(path, "'" + ROOT + "." + member + "' is not a param of intent '" + intent.id() + "'");
            }
        }
    }
}
