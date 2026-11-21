/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi.support;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class SimplePluginContextTest {

    private static final ScheduledHandle NOOP_HANDLE = new ScheduledHandle() {
        @Override
        public void cancel() {
            // no-op
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    private static final Scheduler NOOP_SCHEDULER = new Scheduler() {
        @Override
        public void execute(final Runnable task) {
            // no-op
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            return NOOP_HANDLE;
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            return NOOP_HANDLE;
        }
    };

    @Test
    void raiseNotificationForwardsSourceIdAndSpecToTheRaiser() {
        final String[] gotSource = {null};
        final NotificationSpec[] gotSpec = {null};
        final PluginContext context = new SimplePluginContext("src.x", Map.of(), NOOP_SCHEDULER,
                (source, spec) -> {
                    gotSource[0] = source;
                    gotSpec[0] = spec;
                });

        final NotificationSpec spec = new NotificationSpec(NotificationSeverity.ERROR, "Boom", "details",
                "notification.error", List.of());
        context.raiseNotification(spec);

        assertEquals("src.x", gotSource[0]);
        assertSame(spec, gotSpec[0]);
    }

    @Test
    void raiseNotificationIsANoOpWithoutARaiser() {
        final PluginContext context = new SimplePluginContext("src.x", Map.of(), NOOP_SCHEDULER);
        context.raiseNotification(NotificationSpec.of(NotificationSeverity.INFO, "hi", "evt")); // does not throw
        assertEquals("src.x", context.sourceId());
    }
}
