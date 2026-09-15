package com.soliscode.webui.metadata;

import java.util.Set;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish-time validation of a source table's {@code mode} and {@code refreshMs} (ADR-0035 §4).
 *
 * <p>Its own class for the reason {@link TableParams} is: {@code MetadataValidator} is at its
 * 2000-line Checkstyle cap, and a cohesive group of new rules is exactly what the cap pushes out.
 *
 * <p><strong>Mode is a property of the TABLE, not of its plugin.</strong> One plugin commonly serves
 * both — demo-system pushes its process and history tables and polls its thread table — so a
 * plugin-level flag could not express the case that motivated this. The plugin declares what it is
 * WILLING to do (the {@code SNAPSHOT} capability); the table declares what it IS. The two are joined
 * at reconcile, where both are visible, and never here: publish sees a document and no plugins.
 */
final class TableFeed {

    /** The default, and what every table was before this: the plugin pushes. */
    static final String MODE_SUBSCRIBE = "subscribe";
    /** The plugin answers {@code snapshot}; the framework re-materialises and diffs. */
    static final String MODE_SNAPSHOT = "snapshot";

    private static final Set<String> MODES = Set.of(MODE_SUBSCRIBE, MODE_SNAPSHOT);

    /** `mode` and `refreshMs` require this metadataVersion. */
    private static final String VERSION = "1.16";

    /**
     * The shortest cadence a table may declare.
     *
     * <p>A refresh is a whole re-materialisation of a scope — a directory listing, a process's
     * threads — so a cadence below this is a poll nobody could have budgeted for, and the cost lands
     * on the source rather than on the author who typed the number.
     */
    private static final long MIN_REFRESH_MS = 100;

    private TableFeed() {
    }

    /** One table's declared feed, or the pushed default. */
    record Declared(String mode, long refreshMs) {

        boolean isPull() {
            return MODE_SNAPSHOT.equals(mode);
        }
    }

    /** Check a source table's {@code mode}/{@code refreshMs}, and return what it declares. */
    static Declared check(final JsonNode table, final String base, final String version,
            final BiConsumer<String, String> err) {
        final JsonNode mode = table.path("mode");
        final JsonNode refresh = table.path("refreshMs");
        final boolean declaresEither = isPresent(mode) || isPresent(refresh);
        if (!declaresEither) {
            return new Declared(MODE_SUBSCRIBE, 0);
        }
        if (versionBelow(version)) {
            err.accept(base, "'mode'/'refreshMs' require metadataVersion " + VERSION
                    + " or later (document declares " + version + ")");
            return new Declared(MODE_SUBSCRIBE, 0);
        }
        final String declared = isPresent(mode) ? mode.asText("") : MODE_SUBSCRIBE;
        if (!MODES.contains(declared)) {
            err.accept(base + "/mode", "a table's 'mode' is one of " + new java.util.TreeSet<>(MODES)
                    + ": " + declared);
            return new Declared(MODE_SUBSCRIBE, 0);
        }
        long refreshMs = 0;
        if (isPresent(refresh)) {
            if (!refresh.isIntegralNumber() || refresh.asLong() < 0) {
                err.accept(base + "/refreshMs", "'refreshMs' is a non-negative whole number of"
                        + " milliseconds: " + refresh);
                return new Declared(declared, 0);
            }
            refreshMs = refresh.asLong();
            // A cadence on a PUSHING table is a declaration nothing would honour, and a value nothing
            // reads looks exactly like one that works.
            if (!MODE_SNAPSHOT.equals(declared)) {
                err.accept(base + "/refreshMs", "only a 'snapshot' table has a refresh cadence;"
                        + " a subscribe table is fed by its source as rows change");
            } else if (refreshMs > 0 && refreshMs < MIN_REFRESH_MS) {
                err.accept(base + "/refreshMs", "'refreshMs' is at least " + MIN_REFRESH_MS
                        + "ms: a whole scope is re-materialised on every tick");
            }
        }
        return new Declared(declared, refreshMs);
    }

    private static boolean isPresent(final JsonNode node) {
        return !node.isMissingNode() && !node.isNull();
    }

    /** Lexical comparison is wrong across a two-digit minor ("1.10" &lt; "1.9"), so compare numerically. */
    private static boolean versionBelow(final String version) {
        final String[] parts = version.split("\\.", -1);
        if (parts.length < 2) {
            return true;
        }
        try {
            final int major = Integer.parseInt(parts[0]);
            final int minor = Integer.parseInt(parts[1]);
            return major < 1 || (major == 1 && minor < 16);
        } catch (final NumberFormatException e) {
            return true;
        }
    }
}
