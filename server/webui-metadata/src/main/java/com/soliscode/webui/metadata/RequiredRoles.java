/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A {@code requiredRoles} array: absent or null (everyone), else an array of role strings. ONE rule for
 * every node that carries it (the app, a panel, a command, an action, and since 1.24
 * {@code chrome.eventLog}, ADR-0049), so a gate cannot be checked two ways.
 */
final class RequiredRoles {

    private RequiredRoles() { }

    static void check(final String base, final JsonNode node, final BiConsumer<String, String> err) {
        final JsonNode roles = node.path("requiredRoles");
        if (roles.isMissingNode() || roles.isNull()) {
            return;
        }
        if (!roles.isArray()) {
            err.accept(base + "/requiredRoles", "requiredRoles must be an array of role strings");
            return;
        }
        for (int i = 0; i < roles.size(); i++) {
            if (!roles.get(i).isTextual()) {
                err.accept(base + "/requiredRoles/" + i, "role must be a string");
            }
        }
    }
}
