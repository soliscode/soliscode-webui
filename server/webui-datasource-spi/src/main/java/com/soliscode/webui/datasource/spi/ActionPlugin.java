/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/**
 * A plugin that services ACTIONS (ADR-0029 §8, #148 slice 7).
 *
 * <p>Actions have always been serviceable by plugins — but through {@code DataSourcePlugin.execute}
 * plus {@link Capability#COMMAND}, which conflates "serves data" with "services actions". A plugin
 * that only wanted to answer an action had to declare itself a command-capable data source. This
 * interface is that separation: <strong>implementing it IS the declaration</strong>, and a plugin on
 * this path needs no {@code Capability.COMMAND}.
 *
 * <p><strong>Ownership is per configured instance, and it is exclusive.</strong> A plugin is
 * instantiated per source ({@code PluginContext.sourceId()} — one class, many sources), so if the
 * instance serving a command's source implements this, EVERY command routed to that source is its to
 * service. There is only ever one servicer because there is only ever one method: {@link
 * Plugin#execute} lives on the supertype, and this interface changes only who is ELIGIBLE for it.
 *
 * <p>What it deliberately cannot do is service only <em>action-invoked</em> commands. Nothing
 * server-side distinguishes a command invoked from an action from one invoked from a form — a command
 * is a command, declared with a source. If two callers need different behaviour, that is two commands.
 */
public interface ActionPlugin extends Plugin {

    /**
     * What should this action's parameters default to, and what may they be set to (ADR-0029 §7)?
     *
     * <p>Called when a parameter form or a dropdown OPENS — one-shot, never on render and never
     * re-fired on edit. The host has already proved the action exists in the metadata this caller is
     * entitled to see, and that the caller may reach the table; an implementation answers about
     * parameters, not about permission.
     *
     * <p>Returning {@code null}, or throwing, fails that one surface — not the session, and not any
     * other action. Prefer {@link ActionParams#failed} to say why.
     *
     * <p>The default answers nothing, which is the honest answer for a plugin that implements this SPI
     * only to own command execution.
     *
     * @param request the action, its table and the selected row keys
     * @return the defaults and option lists, or a {@link ActionParams#failed} answer
     */
    default ActionParams params(final ActionParamsRequest request) {
        return ActionParams.of(Map.of(), Map.of());
    }

    /**
     * What the host asks about. Selection KEYS, not rows — the plugin holds the rows.
     *
     * @param actionId      the action's id, as it arrived on the wire
     * @param tableRef      the table the selection belongs to, empty for a scope that has none. Client-supplied:
     *                      the host checks the session may subscribe to a non-empty one and, for a view- or
     *                      row-scoped action, that it equals that view's table (an empty one is accepted
     *                      there only with no selection keys); a global or panel action's table gets the
     *                      entitlement check alone. None of this proves the table's shape
     * @param selectionKeys the keys of the selected rows; empty when nothing is selected
     */
    record ActionParamsRequest(String actionId, String tableRef, List<String> selectionKeys) { }

    /**
     * Defaults and/or option lists. Both halves are independent: a form asks for the first, a dropdown
     * for the second, and an answer may carry either, both, or neither.
     *
     * <p>An EMPTY option list is a real answer meaning "no choices in this context" — the control
     * renders unavailable, not errored.
     *
     * <p>{@code errorCode} and {@code errorMessage} are null on a successful answer ({@link #of}) and
     * set by {@link #failed}; {@link #isFailure()} is whether {@code errorCode} is set.
     *
     * @param defaults     the default value for each parameter, by parameter id; a null map (from code
     *                     outside NullAway) is read as none
     * @param options      the permitted choices for each parameter, by parameter id; a null map (from code
     *                     outside NullAway) is read as none
     * @param errorCode    a stable code the client can act on, or null for a successful answer
     * @param errorMessage a human-readable reason for the failure, or null for a successful answer
     */
    record ActionParams(Map<String, Object> defaults, Map<String, List<String>> options,
            @Nullable String errorCode, @Nullable String errorMessage) {

        /**
         * Copies both maps, and every option list inside the second.
         *
         * <p>The host holds this answer across a network hop and validates it against the target
         * command's schema before encoding it. A plugin that handed back a collection it still mutates
         * would make that validation a snapshot of something else — so the copy is here, in the one
         * constructor every path goes through, rather than a rule the TCK asks plugin authors to obey.
         * A null map means "none", which is what a plugin means by it.
         *
         * @throws NullPointerException if a map holds a null key or value, or an option list a null element
         */
        public ActionParams {
            defaults = defaults == null ? Map.of() : Map.copyOf(defaults);
            options = options == null ? Map.of() : copyOptions(options);
        }

        private static Map<String, List<String>> copyOptions(final Map<String, List<String>> options) {
            // Map.copyOf alone would copy the MAP and share every list in it.
            final Map<String, List<String>> copy = new LinkedHashMap<>();
            options.forEach((param, values) -> copy.put(param, List.copyOf(values)));
            return Map.copyOf(copy);
        }

        /**
         * A successful answer.
         *
         * @param defaults the default value for each parameter, by parameter id; a null map (from code
         *                 outside NullAway) is read as none
         * @param options  the permitted choices for each parameter, by parameter id; a null map (from code
         *                 outside NullAway) is read as none
         * @return an answer with no error
         */
        public static ActionParams of(final Map<String, Object> defaults,
                final Map<String, List<String>> options) {
            return new ActionParams(defaults, options, null, null);
        }

        /**
         * Refuse this one surface, with a stable code the client can act on.
         *
         * @param code    a stable, machine-readable reason
         * @param message a human-readable explanation
         * @return an answer with no defaults or options, for which {@link #isFailure()} is {@code true}
         *         unless {@code code} is null
         */
        public static ActionParams failed(final String code, final String message) {
            return new ActionParams(Map.of(), Map.of(), code, message);
        }

        /**
         * Whether this answer is a refusal.
         *
         * @return {@code true} if {@code errorCode} is set
         */
        public boolean isFailure() {
            return errorCode != null;
        }
    }
}
