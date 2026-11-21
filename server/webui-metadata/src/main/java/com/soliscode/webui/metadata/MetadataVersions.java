/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

/**
 * Comparing two {@code metadataVersion} strings, in one place.
 *
 * <p>One place because the obvious way is wrong and looks right: {@code "1.10".compareTo("1.9")} is
 * negative, so a lexical comparison decides 1.10 predates 1.9 and every version-fenced rule added
 * after 1.9 silently stops fencing. The document's version is a pair of integers and is compared as
 * one.
 */
final class MetadataVersions {

    private MetadataVersions() {
    }

    /**
     * Whether {@code version} is older than {@code major.minor}.
     *
     * <p>An unparseable version counts as older, so a rule fenced by this never fires on a document
     * whose version nobody can read — the unknown-version check reports that separately, and a
     * fence is not the place to also guess.
     */
    static boolean below(final String version, final int major, final int minor) {
        final String[] parts = version.split("\\.", -1);
        if (parts.length < 2) {
            return true;
        }
        try {
            final int declaredMajor = Integer.parseInt(parts[0]);
            final int declaredMinor = Integer.parseInt(parts[1]);
            return declaredMajor < major || (declaredMajor == major && declaredMinor < minor);
        } catch (final NumberFormatException e) {
            return true;
        }
    }
}
