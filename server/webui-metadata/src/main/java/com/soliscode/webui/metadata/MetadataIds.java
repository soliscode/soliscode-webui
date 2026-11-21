/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import org.jspecify.annotations.Nullable;

/**
 * The one rule for what an id in an Application Definition may be.
 *
 * <p>Extracted because it had two implementations and one of them was a stub. Every id an author
 * writes — app, data source, table, column, view, menu, command param — reaches
 * {@code MetadataValidator}'s {@code requireId}, which bounds the length and requires the namespaced
 * identifier shape. A table's <strong>scope</strong> params (ADR-0035) reached neither: they are
 * validated in {@link TableParams}, which checked blank and duplicate and stopped, so a scope param
 * id could be any length and any characters at all.
 *
 * <p>A scope param id is not decoration. It names a column of its table, so an id no column grammar
 * accepts is a reference that cannot resolve; and since #184 it is a protobuf map KEY in the demand
 * value, so an unbounded id is an unbounded record. The reason for the length bound in particular is
 * recorded where it was first written: an unbounded id "would otherwise publish and then fail
 * downstream at a column width (e.g. {@code audit_event.app_id VARCHAR(128)}) — losing an audit row
 * rather than rejecting the document."
 */
final class MetadataIds {

    /**
     * The longest an id may be.
     *
     * <p>128 because that is the width the audit columns were built to, and an id that publishes but
     * cannot be audited is worse than one that is refused.
     */
    static final int MAX_LENGTH = 128;

    private MetadataIds() {
    }

    /**
     * What is wrong with {@code id}, or null when nothing is.
     *
     * <p>Returns a message rather than throwing or taking an error sink, because its two callers
     * report differently: one validates a document node and knows its JSON path, the other is
     * mid-way through a param's own checks and has its own base path. A shared rule that insisted on
     * one reporting style would have been declined by one of them, which is how it came to have two
     * implementations in the first place.
     */
    static @Nullable String problem(final String id) {
        if (id.length() > MAX_LENGTH) {
            return "id exceeds " + MAX_LENGTH + " characters";
        }
        if (!MetadataValidator.ID.matcher(id).matches()) {
            return "id is not a valid namespaced identifier: " + id;
        }
        return null;
    }
}
