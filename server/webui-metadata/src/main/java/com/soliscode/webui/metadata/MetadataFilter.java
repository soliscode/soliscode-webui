/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Entitlement-filtered metadata delivery (doc 09 / metadata-service.md §{@code filteredFor}, #68). A masked
 * traversal of a compiled Application Definition that prunes the UI AFFORDANCES a session's roles do not
 * entitle — panels, actions (at every scope), menu items, command-target actions whose target command is
 * itself role-gated, pack-view command mappings to such a command (ADR-0048), and since 1.24 the first-run
 * entries naming a pruned panel and a role-gated {@code chrome.eventLog} (ADR-0049) — so the client hides
 * them simply because they are absent (no client role state, no security theatre).
 *
 * <p><b>Visibility rule</b> (matches {@code CommandRouter}): a resource is visible iff its {@code
 * requiredRoles} is empty (any authenticated user) OR intersects the session roles.
 *
 * <p><b>Scope (a partial realization of {@code filteredFor}).</b> This hides affordances; it does NOT yet
 * strip the {@code tables[]}/{@code commands[]} DEFINITION sections, so resource/command EXISTENCE can still
 * be inferred from the delivered document. That existence-stripping remains a deferred hardening follow-up.
 *
 * <p><b>Two claims that used to live here were wrong, and #203 is why.</b> "Reauthorizing/dropping
 * already-open subscriptions on a role DOWNGRADE" was listed as deferred; it is implemented —
 * {@code ResumableSession.dropForbiddenSubscriptions} drops them, fail-closed. And "SUBSCRIBE/COMMAND
 * enforcement stays authoritative regardless" was true of COMMAND and false of SUBSCRIBE: the table
 * gate read a configuration property nothing set, so a table's {@code requiredRoles} was inert. Since
 * #203 the document is the policy and the sentence is true as written.
 *
 * <p><b>A table's own {@code requiredRoles} is not read here at all</b> — {@link #permitted} is
 * applied to the app, to panels, to commands and to actions, never to a table — so this class hides
 * no table. The app gate below is the one place a table id becomes invisible, and it does that by
 * emptying every catalog rather than by testing the table.
 *
 * <p>Because the command/table sections are retained, a form view or an {@code editable} binding
 * referencing a command never dangles (the command still exists; the user simply can't invoke it →
 * the server rejects).
 */
public final class MetadataFilter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MetadataFilter() {
    }

    /**
     * Return {@code json} pruned to what {@code roles} entitle. On any parse failure the input is returned
     * unchanged (the definition was already validated at publish; filtering must never break delivery).
     *
     * @param json  a published Application Definition, as JSON text
     * @param roles the session's roles
     * @return the pruned document as JSON text, with server-only fields removed; {@code json} itself when it
     *     does not parse to a JSON object
     */
    public static String filter(final String json, final Set<String> roles) {
        final JsonNode parsed;
        try {
            parsed = MAPPER.readTree(json);
        } catch (final Exception e) {
            return json; // unreachable for a validated definition; never fail delivery on a filter error
        }
        if (!(parsed instanceof final ObjectNode root)) {
            return json;
        }
        // Server-only fields go before anything else, including the app gate, so they cannot survive on
        // any path that returns a PARSED document. The two raw-string returns above are deliberate
        // fail-open ("never fail delivery on a filter error") and are unreachable for a published
        // definition, since the validator parses it and requires an object root.
        stripServerOnly(root);
        // App gate: an app whose roles the session lacks delivers a minimal, interpreter-valid doc — the
        // metadataVersion + app survive; every affordance catalog is emptied.
        if (!permitted(root.get("app"), roles)) {
            return appGatedDoc(root);
        }

        final Set<String> forbiddenCommands = forbiddenCommands(root, roles);

        // First pass: which panels survive (by their own requiredRoles) — needed to prune openPanel/intent
        // actions + menu items that would otherwise point at a pruned panel.
        final Set<String> survivingPanels = new HashSet<>();
        final Set<String> survivingIntents = new HashSet<>();
        prunePanels(root, roles, forbiddenCommands, survivingPanels, survivingIntents);

        // Top-level (global) actions.
        pruneActionArray(root, "actions", roles, forbiddenCommands, survivingPanels, survivingIntents);

        // Menus: drop items pointing at a pruned panel, then collapse empty menus + normalize separators.
        pruneMenus(root, survivingPanels);

        // 1.24 (ADR-0049): the first run and the event log, for this session.
        pruneDefaultWorkspace(root, survivingPanels);
        if (root.path("chrome") instanceof final ObjectNode chrome && chrome.has("eventLog")
                && !permitted(chrome.get("eventLog"), roles)) {
            chrome.remove("eventLog");
        }

        return root.toString();
    }

    /**
     * Drop the panels {@code roles} do not entitle, and prune the survivors' own action lists, recording
     * the surviving panel ids and the intents they declare.
     */
    private static void prunePanels(final ObjectNode root, final Set<String> roles,
            final Set<String> forbiddenCommands, final Set<String> survivingPanels,
            final Set<String> survivingIntents) {
        final JsonNode panels = root.get("panels");
        if (panels instanceof final ArrayNode panelArray) {
            for (final JsonNode panel : panelArray) {
                if (permitted(panel, roles)) {
                    survivingPanels.add(panel.path("id").asText(""));
                    for (final JsonNode intent : panel.path("intents")) {
                        if (intent.isTextual()) {
                            survivingIntents.add(intent.asText());
                        }
                    }
                }
            }
            // Second pass: drop pruned panels, and prune the surviving panels' own action lists.
            final ArrayNode keptPanels = MAPPER.createArrayNode();
            for (final JsonNode panel : panelArray) {
                if (permitted(panel, roles)) {
                    prunePanelActions((ObjectNode) panel, roles, forbiddenCommands, survivingPanels,
                            survivingIntents);
                    keptPanels.add(panel);
                }
            }
            root.set("panels", keptPanels);
        }
    }

    /**
     * {@code defaultWorkspace} (ADR-0049 D1) for this session: a first-run panel the session cannot see is
     * dropped, and so is every link naming one, as a sink or as a source. The client would skip them
     * anyway; pruning keeps a forbidden panel's id out of the session and the document consistent.
     */
    private static void pruneDefaultWorkspace(final ObjectNode root, final Set<String> survivingPanels) {
        if (!(root.get("defaultWorkspace") instanceof final ObjectNode workspace)) {
            return;
        }
        if (workspace.get("panels") instanceof final ArrayNode panels) {
            final ArrayNode kept = MAPPER.createArrayNode();
            panels.forEach(p -> {
                if (survivingPanels.contains(p.asText(""))) {
                    kept.add(p);
                }
            });
            workspace.set("panels", kept);
        }
        if (workspace.get("links") instanceof final ObjectNode links) {
            final ObjectNode kept = MAPPER.createObjectNode();
            links.properties().forEach(e -> {
                if (!survivingPanels.contains(e.getKey()) || !(e.getValue() instanceof final ArrayNode sources)) {
                    return;
                }
                final ArrayNode keptSources = MAPPER.createArrayNode();
                sources.forEach(src -> {
                    if (survivingPanels.contains(src.asText(""))) {
                        keptSources.add(src);
                    }
                });
                kept.set(e.getKey(), keptSources);
            });
            workspace.set("links", kept);
        }
    }

    /**
     * A weak ETag over the FILTERED content plus the normalized role set (an explicit per-role cache
     * partition; doc 08 §Metadata ETag). Different roles ⇒ different filtered content ⇒ different tag.
     *
     * @param filteredJson the output of {@link #filter} for these roles
     * @param roles        the session's roles; their order does not affect the tag
     * @return a weak ETag, {@code W/"…"}
     */
    public static String etag(final String filteredJson, final Set<String> roles) {
        final String normalizedRoles = String.join(",", new TreeSet<>(roles));
        try {
            final MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(filteredJson.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) 0);
            sha.update(normalizedRoles.getBytes(StandardCharsets.UTF_8));
            final byte[] digest = sha.digest();
            final StringBuilder hex = new StringBuilder("W/\"");
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.append('"').toString();
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** The command ids whose {@code requiredRoles} the session does NOT satisfy — a command-target action to
     *  one of these is hidden (else a no-role user sees a button for a command the server would reject). */
    private static Set<String> forbiddenCommands(final ObjectNode root, final Set<String> roles) {
        final Set<String> forbidden = new HashSet<>();
        for (final JsonNode command : root.path("commands")) {
            if (!permitted(command, roles)) {
                forbidden.add(command.path("id").asText(""));
            }
        }
        return forbidden;
    }

    /**
     * Remove fields the client never reads and the server must not disclose.
     *
     * <p>Today that is {@code tables[].sourceOptions} (#217): the per-table option map a plugin reads.
     * For {@code SqlPlugin} its {@code query} value is the operator's **SQL statement** — table names,
     * columns, predicates — and for {@code KafkaConsumerPlugin} its {@code topic} names internal
     * infrastructure.
     *
     * <p><strong>This is not role filtering, and that distinction is the point.</strong> The rest of this
     * class hides affordances a session's roles do not permit; the {@code tables[]} section itself is
     * retained by design (see the class javadoc), so a `requiredRoles` a session DOES satisfy would
     * otherwise have delivered the operator's SQL to that browser. Role-passing does not entitle you to
     * how the data is fetched. Stripped unconditionally, for every session, because the client has no use
     * for it at all — `sourceOptions` appears nowhere in the client.
     *
     * <p>Unconditional also means no metadataVersion fence: a pre-1.18 document cannot legally carry the
     * field, and removing something absent is free.
     */
    private static void stripServerOnly(final ObjectNode root) {
        if (root.get("tables") instanceof final ArrayNode tables) {
            tables.forEach(table -> {
                if (table instanceof final ObjectNode t) {
                    t.remove("sourceOptions");
                }
            });
        }
    }

    /** Prune a panel's panel-scope actions + every view's view-scope actions + row actions (through a layout). */
    private static void prunePanelActions(final ObjectNode panel, final Set<String> roles,
            final Set<String> forbiddenCommands, final Set<String> survivingPanels,
            final Set<String> survivingIntents) {
        pruneActionArray(panel, "actions", roles, forbiddenCommands, survivingPanels, survivingIntents);
        if (panel.get("view") instanceof final ObjectNode view) {
            pruneViewActions(view, roles, forbiddenCommands, survivingPanels, survivingIntents);
        }
        if (panel.get("layout") instanceof final ObjectNode layout) {
            pruneLayoutActions(layout, roles, forbiddenCommands, survivingPanels, survivingIntents);
        }
    }

    private static void pruneLayoutActions(final ObjectNode node, final Set<String> roles,
            final Set<String> forbiddenCommands, final Set<String> survivingPanels,
            final Set<String> survivingIntents) {
        // A layout node is a LEAF (holds `view`) or a SPLIT (holds `children`, each itself a layout node).
        // Handle both — a single-view `layout: { view: {…} }` is a leaf, so its view actions must prune too.
        if (node.get("view") instanceof final ObjectNode view) {
            pruneViewActions(view, roles, forbiddenCommands, survivingPanels, survivingIntents);
        }
        if (node.get("children") instanceof final ArrayNode children) {
            for (final JsonNode child : children) {
                if (child instanceof final ObjectNode childObj) {
                    pruneLayoutActions(childObj, roles, forbiddenCommands, survivingPanels, survivingIntents);
                }
            }
        }
    }

    private static void pruneViewActions(final ObjectNode view, final Set<String> roles,
            final Set<String> forbiddenCommands, final Set<String> survivingPanels,
            final Set<String> survivingIntents) {
        pruneActionArray(view, "actions", roles, forbiddenCommands, survivingPanels, survivingIntents);
        if (view.get("config") instanceof final ObjectNode config) {
            pruneActionArray(config, "rowActions", roles, forbiddenCommands, survivingPanels,
                    survivingIntents);
        }
        pruneCommandMappings(view, forbiddenCommands);
    }

    /**
     * A pack view's command mappings (ADR-0048 D2, #299): drop each intent whose command the session may not
     * use, as a command-target action is dropped, so the panel is told that intent is unavailable and a user
     * without the role never sees a trade affordance. The server's role check still refuses a crafted send.
     */
    private static void pruneCommandMappings(final ObjectNode view, final Set<String> forbiddenCommands) {
        if (!(view.get("commands") instanceof final ObjectNode mappings)) {
            return;
        }
        final List<String> drop = new ArrayList<>();
        mappings.properties().forEach(e -> {
            if (forbiddenCommands.contains(e.getValue().path("command").asText(""))) {
                drop.add(e.getKey());
            }
        });
        mappings.remove(drop);
    }

    /** Replace {@code parent[field]} with the actions that survive the role/target checks. */
    private static void pruneActionArray(final ObjectNode parent, final String field,
            final Set<String> roles, final Set<String> forbiddenCommands, final Set<String> survivingPanels,
            final Set<String> survivingIntents) {
        if (!(parent.get(field) instanceof final ArrayNode actions)) {
            return;
        }
        final ArrayNode kept = MAPPER.createArrayNode();
        for (final JsonNode action : actions) {
            if (keepAction(action, roles, forbiddenCommands, survivingPanels, survivingIntents)) {
                kept.add(action);
            }
        }
        parent.set(field, kept);
    }

    private static boolean keepAction(final JsonNode action, final Set<String> roles,
            final Set<String> forbiddenCommands, final Set<String> survivingPanels,
            final Set<String> survivingIntents) {
        if (!permitted(action, roles)) {
            return false;
        }
        final JsonNode target = action.path("target");
        if (target.has("command")) {
            return !forbiddenCommands.contains(target.path("command").asText(""));
        }
        if (target.has("openPanel")) {
            return survivingPanels.contains(target.path("openPanel").asText(""));
        }
        if (target.has("intent")) {
            return survivingIntents.contains(target.path("intent").asText(""));
        }
        return true; // builtin / unknown target — not panel/command gated here
    }

    /** Drop menu items pointing at a pruned panel, then remove empty menus + normalize separators. */
    private static void pruneMenus(final ObjectNode root, final Set<String> survivingPanels) {
        if (!(root.get("menus") instanceof final ArrayNode menus)) {
            return;
        }
        final ArrayNode keptMenus = MAPPER.createArrayNode();
        for (final JsonNode menu : menus) {
            if (!(menu instanceof final ObjectNode menuObj)
                    || !(menuObj.get("items") instanceof final ArrayNode items)) {
                keptMenus.add(menu);
                continue;
            }
            final List<JsonNode> retained = new ArrayList<>();
            for (final JsonNode item : items) {
                if ("open-panel".equals(item.path("type").asText(""))
                        && !survivingPanels.contains(item.path("panel").asText(""))) {
                    continue; // points at a pruned panel
                }
                retained.add(item);
            }
            final ArrayNode normalized = normalizeSeparators(retained);
            // A menu with no actionable item left (only separators, or nothing) is dropped.
            if (hasActionableItem(normalized)) {
                menuObj.set("items", normalized);
                keptMenus.add(menuObj);
            }
        }
        root.set("menus", keptMenus);
    }

    /** Drop leading/trailing separators and collapse consecutive ones. */
    private static ArrayNode normalizeSeparators(final List<JsonNode> items) {
        final ArrayNode out = MAPPER.createArrayNode();
        boolean pendingSep = false;
        boolean sawItem = false;
        for (final JsonNode item : items) {
            if ("separator".equals(item.path("type").asText(""))) {
                pendingSep = sawItem; // ignore a leading separator
                continue;
            }
            if (pendingSep) {
                out.add(MAPPER.createObjectNode().put("type", "separator"));
                pendingSep = false;
            }
            out.add(item);
            sawItem = true;
        }
        return out;
    }

    private static boolean hasActionableItem(final ArrayNode items) {
        for (final JsonNode item : items) {
            if (!"separator".equals(item.path("type").asText(""))) {
                return true;
            }
        }
        return false;
    }

    /** An app-gated response: a minimal but interpreter-valid doc (metadataVersion + app, empty catalogs). */
    private static String appGatedDoc(final ObjectNode root) {
        final ObjectNode gated = MAPPER.createObjectNode();
        if (root.has("metadataVersion")) {
            gated.set("metadataVersion", root.get("metadataVersion"));
        }
        if (root.has("app")) {
            gated.set("app", root.get("app"));
        }
        gated.set("panels", MAPPER.createArrayNode());
        gated.set("actions", MAPPER.createArrayNode());
        gated.set("menus", MAPPER.createArrayNode());
        return gated.toString();
    }

    /** Visible iff {@code requiredRoles} is absent/empty, or intersects {@code roles}. */
    static boolean permitted(final JsonNode node, final Set<String> roles) {
        if (node == null) {
            return true;
        }
        final JsonNode required = node.path("requiredRoles");
        if (!required.isArray() || required.isEmpty()) {
            return true;
        }
        final Set<String> requiredRoles = new HashSet<>();
        for (final JsonNode role : required) {
            if (role.isTextual()) {
                requiredRoles.add(role.asText());
            }
        }
        return requiredRoles.isEmpty() || !Collections.disjoint(requiredRoles, roles);
    }
}
