package com.soliscode.webui.monolith;

import java.util.HashSet;
import java.util.Set;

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
 * <p>Membership only. What an action's parameters should default to is the servicer's question; this
 * answers whether the id names anything at all, which is the part that has to be checked before a
 * servicer is handed an id it might trust.
 */
public final class ActionIndex {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Set<String> ids;

    private ActionIndex(final Set<String> indexed) {
        this.ids = indexed;
    }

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
     */
    public static ActionIndex forRoles(final String definitionJson, final Set<String> roles) {
        return of(MetadataFilter.filter(definitionJson, roles));
    }

    /** An index over no actions — the answer for a document that could not be parsed. */
    public static ActionIndex empty() {
        return new ActionIndex(Set.of());
    }

    /**
     * Index every action a definition declares, at every scope.
     *
     * <p>An action whose name cannot be spelled unambiguously is simply absent: {@link ActionId#format}
     * refuses it, so it never enters the index and can never be resolved. That is the transitional
     * half of the identifier rule — until action names are identifiers by schema (1.9), one carrying a
     * delimiter cannot use a feature that has to name it.
     */
    public static ActionIndex of(final String definitionJson) {
        final Set<String> ids = new HashSet<>();
        final JsonNode root;
        try {
            root = MAPPER.readTree(definitionJson);
        } catch (final Exception e) {
            return empty(); // an unparseable definition indexes nothing; the caller reports separately
        }
        for (final JsonNode action : root.path("actions")) {
            add(ids, ActionId.Kind.GLOBAL, "", "", action);
        }
        for (final JsonNode panel : root.path("panels")) {
            final String panelId = panel.path("id").asText("");
            for (final JsonNode action : panel.path("actions")) {
                add(ids, ActionId.Kind.PANEL, panelId, "", action);
            }
            // A panel carries EITHER a single `view` OR a `layout` tree — never both, and never a
            // `views` array. A first draft walked one, which the schema has no such thing as: dead
            // code that looks exactly like coverage. This traversal mirrors MetadataValidator's.
            indexView(ids, panelId, panel.path("view"));
            indexLayout(ids, panelId, panel.path("layout"));
        }
        return new ActionIndex(Set.copyOf(ids));
    }

    /** Whether this definition declares the action a wire id names. */
    public boolean contains(final String scopedActionId) {
        return ids.contains(scopedActionId);
    }

    /** How many actions are indexed — for tests and diagnostics, not for behaviour. */
    public int size() {
        return ids.size();
    }

    /** The indexed ids — for tests and diagnostics, not for behaviour. */
    public Set<String> ids() {
        return ids;
    }

    /** A view node's own actions and its row actions; recursion into splits is {@link #indexLayout}. */
    private static void indexView(final Set<String> ids, final String panelId, final JsonNode view) {
        if (view.isMissingNode() || view.isNull()) {
            return;
        }
        final String viewId = view.path("id").asText("");
        for (final JsonNode action : view.path("actions")) {
            add(ids, ActionId.Kind.VIEW, panelId, viewId, action);
        }
        for (final JsonNode action : view.path("config").path("rowActions")) {
            add(ids, ActionId.Kind.ROW, panelId, viewId, action);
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
    private static void indexLayout(final Set<String> ids, final String panelId, final JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return;
        }
        // A split carries `children`; a leaf carries `view`. Nothing else is a layout node, and a
        // node that is neither is a document the validator already rejected.
        if (node.path("children").isArray()) {
            for (final JsonNode child : node.path("children")) {
                indexLayout(ids, panelId, child);
            }
            return;
        }
        indexView(ids, panelId, node.path("view"));
    }

    private static void add(final Set<String> ids, final ActionId.Kind kind, final String panelId,
            final String viewId, final JsonNode action) {
        final String name = action.path("name").asText("");
        if (name.isEmpty()) {
            return;
        }
        final String id = ActionId.format(kind, panelId, viewId, name);
        if (id != null) {
            ids.add(id);
        }
    }
}
