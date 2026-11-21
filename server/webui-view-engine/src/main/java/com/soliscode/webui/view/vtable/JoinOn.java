/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.Objects;

/**
 * One equality pair of a join key: {@code leftColumn} (on the streaming left side) equals
 * {@code rightColumn} (on the materialized right side). A join may have several, forming a composite key
 * (doc 07 — {@code "on": { "<left>": "<right>" }}).
 *
 * @param leftColumn  the column on the streaming left side
 * @param rightColumn the column on the materialized right side it must equal
 */
public record JoinOn(String leftColumn, String rightColumn) {

    /**
     * Validates the components.
     *
     * @throws IllegalArgumentException if either column is blank
     */
    public JoinOn {
        Objects.requireNonNull(leftColumn, "leftColumn");
        Objects.requireNonNull(rightColumn, "rightColumn");
        if (leftColumn.isBlank() || rightColumn.isBlank()) {
            throw new IllegalArgumentException("join columns must not be blank");
        }
    }
}
