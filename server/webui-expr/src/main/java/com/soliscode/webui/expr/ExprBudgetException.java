/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.io.Serial;

import org.jspecify.annotations.Nullable;

/**
 * A budgeted evaluation read or built a value past {@link Expr#BUDGET_LIMIT} (ADR-0055 D3). Distinct from a
 * type error: a command rule that exhausts its budget REJECTS the command, never reads as false, so this
 * passes through {@link Expr#bool}.
 */
public final class ExprBudgetException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** The {@code root.member} whose value was oversized, or null when a concatenation crossed the limit. */
    private final @Nullable String readAs;

    /**
     * An exhausted budget.
     *
     * @param message what was too large
     * @param member the {@code root.member} whose oversized value was read, or null for a concatenation
     */
    public ExprBudgetException(final String message, final @Nullable String member) {
        super(message);
        this.readAs = member;
    }

    /**
     * The {@code root.member} whose oversized value was read (a command rule reads {@code params.<id>}), or
     * null when the limit was crossed by a concatenation of values within it.
     *
     * @return the member path, or null
     */
    public @Nullable String readAs() {
        return readAs;
    }
}
