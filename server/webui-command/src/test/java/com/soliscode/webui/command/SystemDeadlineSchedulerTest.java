/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A throwing deadline task is contained AND logged with its trace, whatever it throws (#335). */
class SystemDeadlineSchedulerTest {

    @Test
    void anErrorFromATaskIsLoggedWithItsTraceAndTheTimerKeepsRunning() throws Exception {
        final List<LogRecord> records = captureWhile(() -> {
            throw new LinkageError("deadline task died");
        });
        assertEquals(1, records.size(), "the Error is logged, not left in an unread future: " + records);
        assertEquals(Level.SEVERE, records.get(0).getLevel());
        assertInstanceOf(LinkageError.class, records.get(0).getThrown(), "the stack trace is attached");
    }

    @Test
    void aRuntimeExceptionFromATaskIsLoggedWithItsTrace() throws Exception {
        final List<LogRecord> records = captureWhile(() -> {
            throw new IllegalStateException("deadline task failed");
        });
        assertEquals(1, records.size(), "the exception is logged: " + records);
        assertEquals(Level.WARNING, records.get(0).getLevel());
        assertInstanceOf(IllegalStateException.class, records.get(0).getThrown(), "the stack trace is attached");
    }

    /** Runs {@code failing}, then a second task on the same timer, and returns what the scheduler logged. */
    private static List<LogRecord> captureWhile(final Runnable failing) throws InterruptedException {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord logRecord) {
                records.add(logRecord);
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing held
            }
        };
        final Logger logger = Logger.getLogger(SystemDeadlineScheduler.class.getName());
        logger.addHandler(capture);
        final CountDownLatch later = new CountDownLatch(1);
        try (SystemDeadlineScheduler scheduler = new SystemDeadlineScheduler()) {
            scheduler.schedule(failing, Duration.ZERO);
            scheduler.schedule(later::countDown, Duration.ZERO);   // single thread: runs after the failing one
            assertTrue(later.await(5, TimeUnit.SECONDS), "the timer stopped running tasks after the failure");
        } finally {
            logger.removeHandler(capture);
        }
        return records;
    }
}
