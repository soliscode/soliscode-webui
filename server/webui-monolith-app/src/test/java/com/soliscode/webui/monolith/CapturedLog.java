/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * What one logger wrote while this is open, as {@code "LEVEL message"} lines with arguments filled in —
 * the text a log file would hold for it, minus the pattern's prefix (#264).
 *
 * <p>Appended from the server's threads, so the list is read under its own lock. INFO and up unless
 * asked for lower: the level is lowered for the capture, if it was higher, and restored on close.
 */
final class CapturedLog extends AppenderBase<ILoggingEvent> implements AutoCloseable {

    private final Logger logger;
    private final Level previous;
    private final List<String> lines = new ArrayList<>();

    private CapturedLog(final Logger target, final Level floor) {
        this.logger = target;
        this.previous = target.getLevel();
        if (!target.isEnabledFor(floor)) {
            target.setLevel(floor);
        }
        start();
        target.addAppender(this);
    }

    static CapturedLog of(final Class<?> source) {
        return of(source, Level.INFO);
    }

    /** As {@link #of(Class)}, capturing from {@code floor} up: DEBUG for the lines #267 escaped there. */
    static CapturedLog of(final Class<?> source, final Level floor) {
        return new CapturedLog((Logger) LoggerFactory.getLogger(source), floor);
    }

    @Override
    protected void append(final ILoggingEvent event) {
        synchronized (lines) {
            lines.add(event.getLevel() + " " + event.getFormattedMessage());
            lines.notifyAll();
        }
    }

    List<String> lines() {
        synchronized (lines) {
            return List.copyOf(lines);
        }
    }

    /** The first line containing {@code marker}, waiting up to {@code timeoutMs}; null if none came. */
    String awaitLine(final String marker, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        do {
            for (final String line : lines()) {
                if (line.contains(marker)) {
                    return line;
                }
            }
            synchronized (lines) {
                lines.wait(50);
            }
        } while (System.nanoTime() < deadline);
        return null;
    }

    @Override
    public void close() {
        logger.detachAppender(this);
        logger.setLevel(previous);
        stop();
    }
}
