/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The rule deciding whether a metadata-supplied asset URL may be published (ADR-0026, #141).
 *
 * <p>Applies to every asset URL that arrives in published metadata: an icon {@code {asset}} ref
 * (actions, menu items, panels), a {@code sounds[].default}, and the {@code default} of a
 * {@code settings[]} declaration of type {@code soundRef}. All of them end up in a browser sink —
 * {@code <img src>} or {@code new Audio()}/{@code fetch()} — so all of them are bounded here.
 *
 * <p><strong>A ref is a same-origin relative path.</strong> Not "https or relative": ADR-0025 ships
 * {@code img-src 'self'}, so a cross-origin asset that passed validation would be blessed at publish
 * and then blocked at render. Accepting exactly what the CSP accepts is the only arrangement in
 * which the two layers cannot disagree.
 *
 * <p><strong>The check is deliberately syntactic, not a URL parse.</strong> The obvious alternative
 * is to resolve against a base and compare origins — but the parser that actually decides is the
 * <em>browser's</em>, which is neither {@code java.net.URI} nor the client's {@code URL}. Deferring
 * to Java's parser would buy robustness in this implementation at the cost of the property that
 * matters more: that this and the TypeScript client are provably the same rule. They are pinned
 * against each other by {@code metadata/vectors/assets/asset-refs.json} (see
 * {@code AssetRefVectorTest}).
 *
 * <p><strong>Why a codepoint range and never the word "whitespace".</strong> JavaScript's
 * {@code /\s/} matches U+00A0, U+2028 and U+FEFF; Java's {@code \s} matches none of them. "Reject
 * whitespace", implemented faithfully in both languages, is two different rules — in the one design
 * whose whole premise is that they are one. Those three codepoints resolve <em>same-origin</em> in a
 * browser, so they are ordinary path characters and are accepted; the fixture pins them as drift
 * canaries.
 *
 * <p>The C0-and-space range is load-bearing for security, not hygiene: browsers <em>strip</em> TAB,
 * LF and CR from a URL before parsing it, so {@code "/\t/evil.com/x.svg"} resolves to
 * {@code //evil.com/x.svg}. A check that looked only at the first two characters would pass it.
 *
 * <p>The {@code check*} methods below apply the rule to metadata nodes and report through a
 * {@code (path, message)} reporter — {@code MetadataValidator::err}. They live here rather than in the
 * validator so the rule, its author-facing wording and every place it is applied stay in one file.
 */
public final class AssetRef {

    /** The highest codepoint in the rejected low range: the C0 controls and SPACE. */
    private static final char MAX_REJECTED_LOW = 0x20;

    /** DEL, the one rejected codepoint above the low range. */
    private static final char DEL = 0x7F;

    private AssetRef() {
        // Utility class.
    }

    /**
     * Whether {@code ref} may be published as an asset URL.
     *
     * @param ref the raw metadata value; {@code null} is not safe
     * @return true when the ref is a same-origin relative path
     */
    public static boolean isSafe(final String ref) {
        if (ref == null || ref.isEmpty()) {
            return false;
        }
        // `//host` is the trap this rule exists for: it looks relative and resolves cross-origin.
        if (ref.startsWith("//")) {
            return false;
        }
        boolean schemeOver = false;
        for (int i = 0; i < ref.length(); i++) {
            final char c = ref.charAt(i);
            if (c <= MAX_REJECTED_LOW || c == DEL) {
                return false;
            }
            // A browser reads `\` as `/` in a special scheme, so `/\evil.com` is `//evil.com`.
            // Rejected wherever it appears rather than positionally: simpler to state, simpler to port.
            if (c == '\\') {
                return false;
            }
            if (c == '/' || c == '?' || c == '#') {
                // The scheme, if there is one, is over by here. A colon later is ordinary data: a
                // timestamp in a query (`x.svg?t=2026-08-20T12:00:00Z`) or a sprite id in a fragment.
                // `?` and `#` terminate the scan as surely as `/` does — a scheme cannot contain either.
                schemeOver = true;
            } else if (c == ':' && !schemeOver) {
                // A colon before any of them IS a scheme delimiter — including in `foo:bar`, which has
                // no slash at all and is parsed as a scheme rather than the relative path it resembles.
                return false;
            }
        }
        return true;
    }

    /**
     * Report the requirement in the author's terms. It names the shapes that ARE legal rather than
     * restating the grammar: someone who wrote {@code https://cdn.example/x.svg} needs to know the asset
     * must be self-hosted, not which codepoint offended.
     */
    private static String requirement(final String what) {
        return what + " asset must be a same-origin relative path such as \"icons/x.svg\" or "
                + "\"/icons/x.svg\": absolute URLs, scheme URLs (javascript:, data:, blob:) and "
                + "protocol-relative \"//host\" refs are rejected, and the asset must be served from the "
                + "origin serving the shell (img-src 'self', ADR-0025)";
    }

    /**
     * Check one required asset-URL node.
     *
     * @param ref  the node holding the URL
     * @param path the error path to report against
     * @param what the noun for the message, e.g. {@code icon} or {@code sound}
     * @param err  the reporter, {@code (path, message)}
     */
    public static void checkAsset(final JsonNode ref, final String path, final String what,
            final BiConsumer<String, String> err) {
        if (ref.isMissingNode() || ref.isNull()) {
            err.accept(path, what + " asset is required");
        } else if (!ref.isTextual()) {
            err.accept(path, what + " asset must be a string");
        } else if (!isSafe(ref.asText())) {
            err.accept(path, requirement(what));
        }
    }

    /**
     * Check an icon ref (doc 07, ADR-0019): a registry token, or an {@code {asset}} object whose asset is
     * a safe ref. Absent or null is fine — the affordance simply shows text.
     *
     * @param icon the icon node (a missing node when the field is absent)
     * @param path the error path to report against
     * @param err  the reporter, {@code (path, message)}
     */
    public static void checkIcon(final JsonNode icon, final String path,
            final BiConsumer<String, String> err) {
        if (icon.isMissingNode() || icon.isNull() || icon.isTextual()) {
            return;
        }
        if (!icon.isObject() || !icon.path("asset").isTextual()) {
            err.accept(path, "icon must be a string token or { \"asset\": \"...\" }");
            return;
        }
        checkAsset(icon.path("asset"), path + "/asset", "icon", err);
    }

    /**
     * Check the {@code sounds[]} block (doc 07; features/notifications-and-sounds.md): one default asset
     * per event class. Validated for the FIRST time in #141 — before it the server had no {@code sounds}
     * handling at all, not even shape, while {@code interpreter.ts} parsed each entry into a
     * {@code SoundDeclaration} whose asset reaches {@code fetch()} and {@code new Audio()}.
     *
     * <p>Shape mirrors the interpreter exactly (an entry is dropped client-side unless {@code event} and
     * {@code default} are both non-empty), so a document that publishes matches what the client plays
     * rather than silently losing a sound.
     *
     * @param sounds the document's root {@code sounds} node (a missing node when it declares none); errors
     *     are reported under {@code /sounds}
     * @param err    the reporter, {@code (path, message)}
     */
    public static void checkSounds(final JsonNode sounds, final BiConsumer<String, String> err) {
        if (sounds.isMissingNode() || sounds.isNull()) {
            return;
        }
        if (!sounds.isArray()) {
            err.accept("/sounds", "must be an array");
            return;
        }
        final Set<String> seen = new HashSet<>();
        for (int i = 0; i < sounds.size(); i++) {
            final JsonNode entry = sounds.get(i);
            final String base = "/sounds/" + i;
            final JsonNode event = entry.path("event");
            if (!event.isTextual() || event.asText().isBlank()) {
                err.accept(base + "/event", "sound requires a non-empty string 'event'");
            } else {
                // ADR-0027: an event class is no longer only a map key — the framework emits a
                // `sound.<event>` SETTING from it, so it has to be a well-formed setting id.
                final String event0 = event.asText();
                if (!MetadataValidator.ID.matcher(event0).matches()) {
                    err.accept(base + "/event", "sound event class must be a valid id (it becomes the "
                            + "'sound." + event0 + "' setting id): " + event0);
                }
                // Duplicates matter more than they look. SoundMap is last-declaration-wins, so the same
                // class declared twice — once locked, once customizable — could emit a user control that
                // silently does nothing, depending on which declaration won.
                if (!seen.add(event0)) {
                    err.accept(base + "/event", "duplicate sound event class: " + event0);
                }
            }
            checkAsset(entry.path("default"), base + "/default", "sound", err);
        }
    }

    /**
     * Check a {@code settings[]} declaration: if it declares {@code type: "soundRef"}, its {@code default}
     * is a METADATA-supplied asset URL, not a user-supplied one. {@code SettingsService} returns it as the
     * effective value whenever no scope holds an override, and the settings widget plays it with
     * {@code new Audio()}.
     *
     * <p>A user's own override <em>value</em> is a different trust path and is deliberately out of scope
     * (ADR-0026 §4): it is bounded by {@code media-src}/{@code connect-src 'self'} and reaches only its
     * author's browser.
     *
     * @param setting one {@code settings[]} entry
     * @param path    that entry's error path; a bad default is reported at {@code path/default}
     * @param err     the reporter, {@code (path, message)}
     */
    public static void checkSettingDeclaration(final JsonNode setting, final String path,
            final BiConsumer<String, String> err) {
        if ("soundRef".equals(setting.path("type").asText(""))) {
            checkAsset(setting.path("default"), path + "/default", "sound", err);
        }
    }
}
