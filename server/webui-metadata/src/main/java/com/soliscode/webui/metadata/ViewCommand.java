/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The command a FORM view names (#287), read the way the client reads it: {@code config.command}, falling back
 * to the top-level {@code command} when that is absent or empty (`str(config['command']) ||
 * str(v['command'])` in the interpreter).
 *
 * <p>Only a STRING names a command on the client: its {@code str()} turns anything else into {@code ''}
 * and falls through to the next key. Jackson's {@code asText} would instead read {@code true} as
 * {@code "true"}, so the two sides would resolve different commands for one document. A present,
 * non-null, non-string value is therefore refused rather than read, which leaves every document publish
 * accepts resolving to the same command on both sides. {@code null} stays "absent", as on the client.
 * Un-gated: no known document carries one.
 *
 * <p>Read for {@code form} views only (#290): no other view type has a command, and every view type
 * reads {@code config} as its own, so a pack view type may declare an option named {@code command}.
 * Reading it here for every type refused such an option's value as an unknown command.
 */
final class ViewCommand {

    private static final List<String> KEYS = List.of("/config/command", "/command");

    private ViewCommand() {
    }

    /** The resolved command, or {@code ""} when the view names none; reports each non-string value. */
    static String read(final JsonNode view, final String base, final BiConsumer<String, String> err) {
        String command = "";
        for (final String key : KEYS) {
            final JsonNode node = view.at(key); // MissingNode when `config` is absent or not an object
            if (node.isTextual()) {
                command = command.isEmpty() ? node.asText() : command;
            } else if (!node.isMissingNode() && !node.isNull()) {
                err.accept(base + key, "a view's command must be a string");
            }
        }
        return command;
    }
}
