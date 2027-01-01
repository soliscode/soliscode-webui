/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

/**
 * The scope-qualified action id — the wire identity of one action (ADR-0029 §7 as gated, #148 slice 6).
 *
 * <p>An action {@code name} is unique only <strong>within its scope</strong>, so a bare name cannot
 * identify a panel, view or row action to a server. The qualified form names the scope too:
 *
 * <pre>
 * global:#new-order
 * panel:panel.blotter#refresh
 * view:panel.blotter/grid#cancel-order
 * row:panel.blotter/grid#set-venue
 * </pre>
 *
 * <p><strong>The scope KIND is part of it, not a decoration.</strong> A view action and a row action
 * can share a panel id, a view id and a name — they are different actions — which is why the ADR's
 * earlier sample ({@code panel.blotter/view0/cancel-order}) was superseded: it cannot tell them apart.
 *
 * <p>This is the Java half of a <strong>mirrored pair</strong>; the TypeScript half is
 * {@code client/packages/protocol/src/action-id.ts}. The two are pinned against each other by
 * {@code protocol/swp/vectors/action-id/ids.json}, because a wire syntax with two independent
 * implementations is a syntax that will one day disagree (#138).
 *
 * <p><strong>No escaping rule.</strong> Panel and view ids are namespaced identifiers, which cannot
 * contain {@code :}, {@code /} or {@code #}; action names must be too, a rule that rides
 * {@code metadataVersion} 1.9. Escaping was rejected as a permanent cross-language canonicalisation
 * burden for a problem the schema can simply not have.
 */
public final class ActionId {

    /**
     * A namespaced identifier — the schema's own rule for a panel, view or (from 1.9) action id.
     *
     * <p>Spelled once and composed into the three grammars below, rather than re-checked part by
     * part. A first draft parsed by hand — find the delimiters, slice, validate each piece — and grew
     * guards against duplicate and out-of-order delimiters that ALL survived their mutations: every
     * malformed id they were meant to catch was already caught by an identifier check further down.
     * Redundant guards look exactly like working ones, and reasoning about which are load-bearing is
     * exactly the reasoning a grammar makes unnecessary.
     *
     * <p>Every quantifier is possessive, which the TypeScript half has no need of: Java repeats any other
     * group by recursion, and a client's id of some 16 KB overflowed the stack (#402). The language is the
     * same, because nothing that may follow an identifier can also continue one.
     */
    private static final String IDENT = "[A-Za-z][A-Za-z0-9]*+(?:[._-][A-Za-z0-9]++)*+";

    /** {@code global:#name} */
    private static final Pattern GLOBAL_ID = Pattern.compile("^global:#(" + IDENT + ")$");

    /** {@code panel:<panelId>#name} */
    private static final Pattern PANEL_ID = Pattern.compile("^panel:(" + IDENT + ")#(" + IDENT + ")$");

    /** {@code view:<panelId>/<viewId>#name} and its {@code row:} twin */
    private static final Pattern LEAF_ID = Pattern.compile(
            "^(view|row):(" + IDENT + ")/(" + IDENT + ")#(" + IDENT + ")$");

    /** The name/id rule on its own, for {@link #format}. */
    private static final Pattern IDENT_ONLY = Pattern.compile("^" + IDENT + "$");

    /** The scopes an action can be declared at. {@code menu} is client-only and has no wire identity. */
    public enum Kind { GLOBAL, PANEL, VIEW, ROW }

    /**
     * A parsed id. {@code panelId} and {@code viewId} are empty where the scope does not carry them.
     */
    public record Parsed(Kind kind, String panelId, String viewId, String name) { }

    private ActionId() {
    }

    /**
     * Render a scope + name as the wire id, or {@code null} when any part cannot be spelled
     * unambiguously.
     *
     * <p>Refusing is the point: until action names are identifiers by schema (1.9), one containing
     * {@code :}, {@code /} or {@code #} would produce an id that parses back as something else. An
     * action that cannot be named on the wire simply cannot use a feature that has to name it — a
     * bounded loss, where a mis-parsed id is an action invoked by mistake.
     */
    public static @Nullable String format(final Kind kind, final String panelId, final String viewId,
            final String name) {
        if (!IDENT_ONLY.matcher(name).matches()) {
            return null;
        }
        return switch (kind) {
            case GLOBAL -> "global:#" + name;
            case PANEL -> IDENT_ONLY.matcher(panelId).matches() ? "panel:" + panelId + "#" + name : null;
            case VIEW, ROW -> IDENT_ONLY.matcher(panelId).matches()
                    && IDENT_ONLY.matcher(viewId).matches()
                    ? kind.name().toLowerCase(Locale.ROOT) + ":" + panelId + "/" + viewId + "#" + name
                    : null;
        };
    }

    /**
     * Parse a wire id, or {@code null} if it is not one.
     *
     * <p>Anchored and total: the grammar either matches or it does not, so there is no
     * partially-valid id and nothing to guess at. A parser that guessed would let a malformed id
     * resolve to a real action, which is the only outcome worse than not resolving at all.
     */
    public static @Nullable Parsed parse(final String id) {
        final Matcher leaf = LEAF_ID.matcher(id);
        if (leaf.matches()) {
            return new Parsed("view".equals(leaf.group(1)) ? Kind.VIEW : Kind.ROW,
                    leaf.group(2), leaf.group(3), leaf.group(4));
        }
        final Matcher panel = PANEL_ID.matcher(id);
        if (panel.matches()) {
            return new Parsed(Kind.PANEL, panel.group(1), "", panel.group(2));
        }
        final Matcher global = GLOBAL_ID.matcher(id);
        return global.matches() ? new Parsed(Kind.GLOBAL, "", "", global.group(1)) : null;
    }
}
