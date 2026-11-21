/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish rules for a command's server-side defaulting contract (ADR-0029 §7/§9, #148 slice 5).
 *
 * <p>A sibling of {@link ActionControls} rather than another method on {@code MetadataValidator},
 * which is at its 2000-line Checkstyle cap — and the cap is doing its job here: a rule about what a
 * COMMAND may declare reads better beside the other extracted rules than buried in the walk.
 */
final class CommandDefaults {

    private CommandDefaults() {
    }

    /**
     * Check `defaultsFromServer`: this command's parameter form asks the server what its parameters
     * should default to, when it OPENS (never on render, never re-fired on edit).
     *
     * <p><strong>On the COMMAND, not the action</strong> (§9 as gated). It is the opt-in to ask about
     * <em>this command's</em> parameters, and slice 7's servicer is routed by the target command — so
     * on the action, two actions aiming at one command could disagree about whether server defaults
     * are part of correctness. Its sibling {@code optionsFromServer} stays on the action, and the
     * asymmetry is the point: that one is about a dropdown CONTROL's value list, a property of the
     * affordance rather than of the command.
     *
     * <p>A command with no parameters is REJECTED rather than tolerated. The flag would publish
     * cleanly, cost a round trip every time the form opened, and have nowhere to put the answer —
     * which is the shape this ADR keeps finding: a declaration that is accepted and then means
     * nothing.
     */
    static void check(final JsonNode command, final String base, final BiConsumer<String, String> err) {
        final JsonNode flag = command.path("defaultsFromServer");
        if (flag.isMissingNode() || flag.isNull()) {
            return;
        }
        if (!flag.isBoolean()) {
            err.accept(base + "/defaultsFromServer", "'defaultsFromServer' must be a boolean");
            return;
        }
        if (!flag.asBoolean()) {
            return;
        }
        final JsonNode params = command.path("params");
        if (!params.isArray() || params.isEmpty()) {
            err.accept(base + "/defaultsFromServer",
                    "'defaultsFromServer' on a command with no 'params' would ask the server on every "
                            + "open and have nowhere to put the answer");
        }
    }
}
