/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** #264: lines anyone can cause are bounded per window, and what was dropped is said, not lost. */
class LogBudgetTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final LogBudget budget = new LogBudget(2, 100, now::get);

    @Test
    void admitsUpToTheBudgetThenSuppresses() {
        assertEquals(0, budget.admit());
        assertEquals(0, budget.admit());
        assertEquals(LogBudget.SUPPRESSED, budget.admit());
        assertEquals(LogBudget.SUPPRESSED, budget.admit());
    }

    @Test
    void theNextAdmittedLineCarriesTheCountOnceAndOnlyOnce() {
        budget.admit();
        budget.admit();
        budget.admit();
        budget.admit();
        budget.admit();
        now.addAndGet(100); // a new window
        assertEquals(3, budget.admit(), "three were dropped in the last window");
        assertEquals(0, budget.admit(), "and the debt is paid by the line that reported it");
    }

    @Test
    void aWindowJustShortOfItsLengthIsStillTheSameWindow() {
        budget.admit();
        budget.admit();
        now.addAndGet(99);
        assertEquals(LogBudget.SUPPRESSED, budget.admit());
    }

    @Test
    void resetForgivesTheDebtAndRefillsTheWindow() {
        budget.admit();
        budget.admit();
        budget.admit();
        budget.reset();
        assertEquals(0, budget.admit());
    }
}
