package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.protocol.ActionId;

/**
 * Supplies an action's parameter defaults and option lists (ADR-0029 §7, #148 slice 6).
 *
 * <p><strong>Nothing implements this yet, and that is the slice boundary.</strong> The servicer is
 * whatever the {@code ActionPlugin} SPI turns out to be (§8, the next slice); until one is bound the
 * session <em>does not advertise the capability</em>, and the ADR's own fallback covers what happens
 * then — {@code optionsFromServer} and {@code defaultsFromServer} go inert, the form opens on its
 * static defaults and the dropdown shows its declared enum. Advertising a capability is a production
 * contract, so a placeholder servicer would either lie about what the deployment can do or harden
 * behaviour before the interface that owns it exists.
 *
 * <p>The seam is here rather than in the plugin host because the frame handler needs something to call
 * and the ordering of the slices should not decide the shape of the interface.
 */
public interface ActionParamsService {

    /** What the servicer answers with. A null {@link #error()} means the other two fields are the answer. */
    record Answer(Map<String, Object> defaults, Map<String, List<String>> options, Error error) {

        public static Answer of(final Map<String, Object> defaults,
                final Map<String, List<String>> options) {
            return new Answer(defaults, options, null);
        }

        public static Answer failed(final String code, final String message) {
            return new Answer(Map.of(), Map.of(), new Error(code, message));
        }
    }

    /** A stable code plus a human message — the same shape a command rejection already uses. */
    record Error(String code, String message) { }

    /**
     * Resolve defaults and options for one action over one selection.
     *
     * @param action the parsed scope-qualified id; already checked to name a real action in the
     *     entitlement-filtered metadata the caller can see, so an implementation never has to decide
     *     whether an action exists — only what its parameters should be
     * @param tableRef the table the selection belongs to; empty for a scope that has none
     * @param selectionKeys the selected row KEYS, already bounded by the frame handler
     */
    Answer resolve(ActionId.Parsed action, String tableRef, List<String> selectionKeys);
}
