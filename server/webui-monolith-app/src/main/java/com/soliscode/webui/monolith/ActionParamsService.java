/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.protocol.ActionId;

/**
 * Supplies an action's parameter defaults and option lists (ADR-0029 §7, #148 slice 6).
 *
 * <p>The implementation is {@link PluginActionParamsService}, which routes to an {@code ActionPlugin}
 * (§8). Until one is bound the session <em>does not advertise the capability</em>, and the ADR's own
 * fallback covers what happens then — {@code optionsFromServer} and {@code defaultsFromServer} go
 * inert, the form opens on its static defaults and the dropdown shows its declared enum.
 *
 * <p>The seam is here rather than in the plugin host because the frame handler needs something to call
 * and neither side should have to know how the other resolves a plugin.
 */
public interface ActionParamsService {

    /**
     * What the servicer answers with. A null {@link #error()} means the other two fields are the answer.
     *
     * @param defaults each parameter's default value, by parameter name
     * @param options each parameter's offered choices, by parameter name
     * @param error why the request could not be serviced, or {@code null} when it was; when it is set,
     *     the frame handler ignores {@code defaults} and {@code options}
     */
    record Answer(Map<String, Object> defaults, Map<String, List<String>> options, @Nullable Failure error) {

        /**
         * A successful answer.
         *
         * @param defaults each parameter's default value, by parameter name
         * @param options each parameter's offered choices, by parameter name
         * @return an answer with no {@link #error()}
         */
        public static Answer of(final Map<String, Object> defaults,
                final Map<String, List<String>> options) {
            return new Answer(defaults, options, null);
        }

        /**
         * A failed answer, with no defaults and no options.
         *
         * @param code the stable failure code, such as {@code ACTION_PARAMS_FAILED}
         * @param message the human-readable reason
         * @return an answer whose {@link #error()} carries the code and message
         */
        public static Answer failed(final String code, final String message) {
            return new Answer(Map.of(), Map.of(), new Failure(code, message));
        }
    }

    /**
     * A stable code plus a human message — the same shape a command rejection already uses.
     *
     * @param code the stable failure code, such as {@code ACTION_PARAMS_FAILED}
     * @param message the human-readable reason
     */
    record Failure(String code, String message) { }

    /**
     * One resolved request. Every field has already been checked by the frame handler, which is why
     * they travel together: an implementation decides what the parameters should be, never whether the
     * action exists, whether the caller may see it, or whether it is parameterized at all.
     *
     * @param action the parsed scope-qualified id
     * @param actionId the same id as it arrived on the wire — what a servicer passes to a plugin
     * @param commandId the action's TARGET command, read from the same metadata snapshot that proved
     *     the action exists. Never blank: an action targeting anything else is rejected before here
     * @param sourceId the data source that command names, from that SAME snapshot. Routing reads this
     *     rather than looking the command up again, because the second lookup is against whatever is
     *     active by then — and a republish landing between the two would route the answer to a
     *     different plugin than the one the client is about to invoke
     * @param tableRef the table the selection belongs to; empty for a scope that has none
     * @param selectionKeys the selected row KEYS, already bounded by the frame handler
     */
    record Request(ActionId.Parsed action, String actionId, String commandId, String sourceId,
            String tableRef, List<String> selectionKeys) { }

    /**
     * Resolve defaults and options for one action over one selection.
     *
     * @param request the action and selection, as the session admitted it: the action is in the caller's
     *                action index and, when a table is named, the caller may read it ({@code canRead}) and,
     *                for a view- or row-scoped action, it is that view's table; a global or panel action's
     *                table is checked for RBAC only. The session's classification checks this before calling
     * @return the defaults and options, or a failed answer carrying the reason
     */
    Answer resolve(Request request);
}
