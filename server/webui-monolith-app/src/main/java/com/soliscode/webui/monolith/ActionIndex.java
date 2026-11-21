/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.MetadataFilter;
import com.soliscode.webui.protocol.ActionId;

/**
 * The scope-qualified action ids an Application Definition declares (ADR-0029 §7, #148 slice 6).
 *
 * <p>Nothing server-side resolved an action by id before this: publish validation walks the tree and
 * keys nothing, and {@code CommandCatalog} keys by a <em>bare</em> command id — which is exactly why
 * §7 says a bare name cannot identify a panel, view or row action. So this is a new index, built the
 * same way the command catalog is: parse once, hold an immutable snapshot, swap it on activation.
 *
 * <p>It lives in the app module rather than {@code webui-metadata} because it spans both: it parses a
 * definition and it speaks the wire id syntax. {@code webui-metadata} does not depend on
 * {@code webui-protocol}, and it should not start to for one index.
 *
 * <p><strong>Build it from the FILTERED definition.</strong> {@link MetadataFilter} already prunes the
 * affordances a principal's roles do not entitle, and an index built from the unfiltered document
 * would answer "yes, that action exists" about one delivery hides — proving its existence through a
 * side channel the UI never showed. An id that is not in this index is "no such action", never
 * "forbidden", for the same reason.
 *
 * <p>It answers two questions and no more: whether the id names anything at all, and — since slice 7 —
 * what that action TARGETS. The second is routing metadata, not identity: §7 routes an action to a
 * servicer through its target command's source, and the action's own UI scope says nothing about which
 * plugin owns it. Reading the target from the same snapshot that proved the action exists is what keeps
 * the two answers about the same document; a catalog consulted separately can drift underneath.
 *
 * <p>What an action's parameters should default to remains the servicer's question.
 */
public final class ActionIndex {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, Entry> entries;

    private ActionIndex(final Map<String, Entry> indexed) {
        this.entries = indexed;
    }

    /** What an action's {@code target} declares — exactly one kind, per the schema (ADR-0019). */
    public enum TargetKind {
        /** {@code target.command}: the only kind with server-side parameters. */
        COMMAND,
        /** {@code target.openPanel}. */
        OPEN_PANEL,
        /** {@code target.builtin}. */
        BUILTIN,
        /** {@code target.intent}. */
        INTENT,
        /** A target the schema does not know, or an action with none. */
        NONE
    }

    /**
     * One indexed action.
     *
     * @param kind what it targets
     * @param commandId the target command id when {@link #kind()} is {@link TargetKind#COMMAND},
     *     otherwise the empty string — never null, so a caller cannot accidentally route on a null
     * @param sourceId the data source of the target command, read from the SAME document — so
     *     routing never resolves the command through a catalog that can be swapped underneath it.
     *     Empty when {@link #kind()} is not {@link TargetKind#COMMAND}
     * @param viewTable the table of the VIEW that declares it, for a view- or row-scoped action;
     *     empty for a global or panel action, which is declared against no view. This is the only
     *     server-side statement of which table an action belongs to, and it comes from the document
     *     rather than from the request — which is the point: the request's {@code table_ref} is
     *     client-supplied and reaches a plugin that will read rows under it
     */
    public record Entry(TargetKind kind, String commandId, String sourceId, String viewTable) { }

    /**
     * Index a definition as ONE PRINCIPAL sees it: filter first, then index.
     *
     * <p>The two steps belong together, and this exists because they were separable. An index built
     * from the unfiltered document answers "yes, that action exists" about one delivery hides, which
     * leaks its existence through the difference between two error codes — and the mutation that made
     * it do so survived every test, because the profile the integration tests run under grants roles
     * that see everything. Filtered and unfiltered were the same string, so the bug was invisible
     * exactly where it was checked.
     *
     * <p>Behind one call, the mutation has to happen inside a function whose own test uses a
     * role-gated document.
     *
     * @param definitionJson the Application Definition as JSON, unfiltered
     * @param roles the principal's roles, which decide what {@link MetadataFilter} prunes
     * @return an index of the actions those roles see; {@link #empty()} if the filtered document
     *     cannot be parsed
     */
    public static ActionIndex forRoles(final String definitionJson, final Set<String> roles) {
        return of(MetadataFilter.filter(definitionJson, roles));
    }

    /**
     * An index over no actions — the answer for a document that could not be parsed.
     *
     * @return an index that contains nothing
     */
    public static ActionIndex empty() {
        return new ActionIndex(Map.of());
    }

    /**
     * Index every action a definition declares, at every scope.
     *
     * <p>An action whose name cannot be spelled unambiguously is simply absent: {@link ActionId#format}
     * refuses it, so it never enters the index and can never be resolved. That is the transitional
     * half of the identifier rule — until action names are identifiers by schema (1.9), one carrying a
     * delimiter cannot use a feature that has to name it.
     *
     * @param definitionJson the Application Definition as JSON, indexed as given (callers pass the
     *     filtered document; see {@link #forRoles})
     * @return an index of every action whose id can be formatted; {@link #empty()} if the JSON cannot
     *     be parsed
     */
    public static ActionIndex of(final String definitionJson) {
        final Map<String, Entry> ids = new HashMap<>();
        final JsonNode root;
        try {
            root = MAPPER.readTree(definitionJson);
        } catch (final Exception e) {
            return empty(); // an unparseable definition indexes nothing; the caller reports separately
        }
        // commandId → its source, from THIS document. One field read, not a second implementation of
        // CommandCatalog: the catalog still owns compilation and validation, and this owns only the
        // fact that has to come from the same snapshot as the action it routes.
        final Map<String, String> commandSources = new HashMap<>();
        for (final JsonNode command : root.path("commands")) {
            final String commandId = command.path("id").asText("");
            if (!commandId.isEmpty()) {
                commandSources.put(commandId, command.path("source").asText(""));
            }
        }
        for (final JsonNode action : root.path("actions")) {
            add(ids, commandSources, ActionId.Kind.GLOBAL, "", "", action);
        }
        for (final JsonNode panel : root.path("panels")) {
            final String panelId = panel.path("id").asText("");
            for (final JsonNode action : panel.path("actions")) {
                add(ids, commandSources, ActionId.Kind.PANEL, panelId, "", action);
            }
            // A panel carries EITHER a single `view` OR a `layout` tree — never both, and never a
            // `views` array. A first draft walked one, which the schema has no such thing as: dead
            // code that looks exactly like coverage. This traversal mirrors MetadataValidator's.
            indexView(ids, commandSources, panelId, panel.path("view"));
            indexLayout(ids, commandSources, panelId, panel.path("layout"));
        }
        return new ActionIndex(Map.copyOf(ids));
    }

    /**
     * Whether this definition declares the action a wire id names.
     *
     * @param scopedActionId the scope-qualified action id as it arrives on the wire ({@link ActionId})
     * @return {@code true} if the id is indexed
     */
    public boolean contains(final String scopedActionId) {
        return entries.containsKey(scopedActionId);
    }

    /**
     * What the action a wire id names targets, or {@code null} if this definition declares no such action.
     *
     * @param scopedActionId the scope-qualified action id as it arrives on the wire ({@link ActionId})
     * @return the action's entry, or {@code null} if the id is not indexed
     */
    public @Nullable Entry entry(final String scopedActionId) {
        return entries.get(scopedActionId);
    }

    /**
     * How many actions are indexed — for tests and diagnostics, not for behaviour.
     *
     * @return the number of indexed action ids
     */
    public int size() {
        return entries.size();
    }

    /**
     * The indexed ids — for tests and diagnostics, not for behaviour.
     *
     * @return the scope-qualified ids, as an unmodifiable view
     */
    public Set<String> ids() {
        return entries.keySet();
    }

    /** A view node's own actions and its row actions; recursion into splits is {@link #indexLayout}. */
    private static void indexView(final Map<String, Entry> ids, final Map<String, String> commandSources,
            final String panelId, final JsonNode view) {
        if (view.isMissingNode() || view.isNull()) {
            return;
        }
        final String viewId = view.path("id").asText("");
        // The view's OWN table. A view- or row-scoped action acts on the rows of the view that
        // declares it, and that binding exists only in the document — the request's table_ref is
        // client-supplied.
        final String viewTable = view.path("table").asText("");
        for (final JsonNode action : view.path("actions")) {
            add(ids, commandSources, ActionId.Kind.VIEW, panelId, viewId, viewTable, action);
        }
        for (final JsonNode action : view.path("config").path("rowActions")) {
            add(ids, commandSources, ActionId.Kind.ROW, panelId, viewId, viewTable, action);
        }
    }

    /**
     * A panel's layout tree: a split carries {@code children}, a leaf carries a view.
     *
     * <p>A defaulted view id is NOT reconstructed here. The client numbers an id-less view
     * {@code view0}, {@code view1}, … in document order, and an index that guessed the same sequence
     * would be a second implementation of that numbering — one that agrees until a nested split makes
     * it disagree. An action under an id-less view is therefore not addressable, which is a bounded
     * loss with a one-word fix in the document.
     */
    private static void indexLayout(final Map<String, Entry> ids, final Map<String, String> commandSources,
            final String panelId, final JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return;
        }
        // A split carries `children`; a leaf carries `view`. Nothing else is a layout node, and a
        // node that is neither is a document the validator already rejected.
        if (node.path("children").isArray()) {
            for (final JsonNode child : node.path("children")) {
                indexLayout(ids, commandSources, panelId, child);
            }
            return;
        }
        indexView(ids, commandSources, panelId, node.path("view"));
    }

    private static void add(final Map<String, Entry> ids, final Map<String, String> commandSources,
            final ActionId.Kind kind, final String panelId, final String viewId, final JsonNode action) {
        add(ids, commandSources, kind, panelId, viewId, "", action);
    }

    private static void add(final Map<String, Entry> ids, final Map<String, String> commandSources,
            final ActionId.Kind kind, final String panelId, final String viewId, final String viewTable,
            final JsonNode action) {
        final String name = action.path("name").asText("");
        if (name.isEmpty()) {
            return;
        }
        final String id = ActionId.format(kind, panelId, viewId, name);
        if (id != null) {
            ids.put(id, target(action.path("target"), commandSources, viewTable));
        }
    }

    /**
     * Read the one target key an action declares. The schema requires EXACTLY one (ADR-0019), and the
     * validator has already enforced that on the published document — so this reads rather than
     * re-decides, and anything it does not recognise is {@link TargetKind#NONE} rather than a guess.
     */
    private static Entry target(final JsonNode target, final Map<String, String> commandSources,
            final String viewTable) {
        final String command = target.path("command").asText("");
        if (!command.isEmpty()) {
            return new Entry(TargetKind.COMMAND, command,
                    commandSources.getOrDefault(command, ""), viewTable);
        }
        if (!target.path("openPanel").asText("").isEmpty()) {
            return new Entry(TargetKind.OPEN_PANEL, "", "", viewTable);
        }
        if (!target.path("builtin").asText("").isEmpty()) {
            return new Entry(TargetKind.BUILTIN, "", "", viewTable);
        }
        if (!target.path("intent").asText("").isEmpty()) {
            return new Entry(TargetKind.INTENT, "", "", viewTable);
        }
        return new Entry(TargetKind.NONE, "", "", viewTable);
    }
}
