/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.datasource;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.FieldError;

/**
 * A {@link CommandCallback} test double for the TCK. It records the lifecycle and detects contract
 * violations — more than one terminal call ({@code result}/{@code reject}), an {@code ack} after a
 * terminal, or a duplicate {@code ack} — while still releasing the test on the first terminal.
 */
final class TckCommandCallback implements CommandCallback {

    private final CountDownLatch terminal = new CountDownLatch(1);
    private final CountDownLatch violationLatch = new CountDownLatch(1);
    private final AtomicInteger acks = new AtomicInteger();
    private final AtomicInteger terminals = new AtomicInteger();
    private volatile boolean violation;

    @Override
    public void ack() {
        if (terminals.get() > 0 || acks.incrementAndGet() > 1) {
            flagViolation();   // ack after terminal, or a second ack
        }
    }

    @Override
    public void result(final FieldMap payload) {
        recordTerminal();
    }

    @Override
    public void reject(final String code, final String message, final List<FieldError> fieldErrors) {
        recordTerminal();
    }

    private void recordTerminal() {
        if (terminals.incrementAndGet() > 1) {
            flagViolation();   // more than one terminal call
        }
        terminal.countDown();
    }

    private void flagViolation() {
        violation = true;
        violationLatch.countDown();
    }

    boolean awaitTerminal(final long timeout, final TimeUnit unit) throws InterruptedException {
        return terminal.await(timeout, unit);
    }

    /** Wait up to the window for a (possibly late/async) violation; returns true if none was seen. */
    boolean awaitNoViolation(final long timeout, final TimeUnit unit) throws InterruptedException {
        return !violationLatch.await(timeout, unit);
    }

    int terminalCalls() {
        return terminals.get();
    }

    boolean sawViolation() {
        return violation;
    }
}
