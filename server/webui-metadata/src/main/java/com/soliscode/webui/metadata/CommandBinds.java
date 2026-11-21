/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Set;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.expr.ExprParseException;
import com.soliscode.webui.expr.ExprParser;

/**
 * A command {@code bind} (ADR-0019 B5b): an object mapping each of a command's params to an
 * action-expression string. ONE check for both places a bind appears, a command-target action and a pack
 * view's command mapping (ADR-0048 D2), so the two cannot drift.
 */
final class CommandBinds {

    private CommandBinds() { }

    /**
     * Refuse a bind that is not an object, a key that is not a param of {@code command}, or a value that is
     * not an expression string the client would compile. Shape and type mismatches match what the client
     * drops, so publish-time accept tracks client render. No trim or blank exemption, unlike a guard: the
     * client compiles a bind source as-is, so a blank one is a parse error.
     *
     * @return whether the bind is an object (so a caller may go on to read its entries)
     */
    static boolean check(final JsonNode bind, final String base, final String command, final Set<String> params,
            final BiConsumer<String, String> err) {
        if (!bind.isObject()) {
            err.accept(base, "bind must be an object mapping a command param to an action-expression string");
            return false;
        }
        bind.properties().forEach(entry -> {
            final String param = entry.getKey();
            if (!params.contains(param)) {
                err.accept(base + "/" + param, "bind param '" + param + "' is not a param of command " + command);
            } else if (!entry.getValue().isTextual()) {
                err.accept(base + "/" + param, "bind param '" + param + "' must be an action-expression string");
            } else {
                try {
                    ExprParser.check(entry.getValue().asText());
                } catch (final ExprParseException e) {
                    err.accept(base + "/" + param, "bind param '" + param
                            + "' is not a valid action expression: " + e.getMessage());
                }
            }
        });
        return true;
    }
}
