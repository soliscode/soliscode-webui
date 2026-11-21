/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketSimulatorCommandTest {

    private static final Scheduler NOOP_SCHEDULER = new Scheduler() {
        @Override
        public void execute(final Runnable task) {
            // no-op
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            return handle();
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            return handle();
        }

        private ScheduledHandle handle() {
            return new ScheduledHandle() {
                @Override
                public void cancel() {
                    // no-op
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }
            };
        }
    };

    private static final class CapturingCallback implements CommandCallback {
        private String rejectCode;
        private FieldMap result;

        @Override
        public void ack() {
            // not asserted
        }

        @Override
        public void result(final FieldMap payload) {
            this.result = payload;
        }

        @Override
        public void reject(final String code, final String message, final List<FieldError> fieldErrors) {
            this.rejectCode = code;
        }
    }

    private static MarketSimulatorPlugin started(final BiConsumer<String, NotificationSpec> raiser) {
        final MarketSimulatorPlugin plugin = new MarketSimulatorPlugin();
        plugin.init(new SimplePluginContext("prices-sim", Map.of(), NOOP_SCHEDULER, raiser));
        return plugin;
    }

    private static CommandRequest order(final long qty) {
        return new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "AAPL").int64("qty", qty).build(),
                Map.of(), Duration.ofSeconds(2));
    }

    @Test
    void overLimitOrderRejectsAndRaisesANotification() {
        final List<NotificationSpec> raised = new ArrayList<>();
        final CapturingCallback callback = new CapturingCallback();

        started((source, spec) -> raised.add(spec)).execute(order(2_000_000L), callback);

        assertEquals("POSITION_LIMIT", callback.rejectCode);
        assertEquals(1, raised.size());
        assertEquals("notification.order-reject", raised.get(0).eventClass());
    }

    @Test
    void aNotificationFailureDoesNotCorruptTheReject() {
        final CapturingCallback callback = new CapturingCallback();

        started((source, spec) -> {
            throw new IllegalStateException("notify boom");
        }).execute(order(2_000_000L), callback);

        // The reject is terminal first; the contained notification failure can't turn it into INTERNAL.
        assertEquals("POSITION_LIMIT", callback.rejectCode);
    }

    @Test
    void inLimitOrderSucceedsWithoutANotification() {
        final List<NotificationSpec> raised = new ArrayList<>();
        final CapturingCallback callback = new CapturingCallback();

        started((source, spec) -> raised.add(spec)).execute(order(100L), callback);

        assertNull(callback.rejectCode);
        assertEquals("ok", callback.result.getString("status"));
        assertTrue(raised.isEmpty());
    }
}
