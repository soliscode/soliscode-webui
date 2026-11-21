/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Container-free checks of the SQL plugin's validation and early-rejection paths (no DB connection). */
class SqlPluginUnitTest {

    private static final Map<String, String> CONFIG = Map.of("jdbcUrl", "jdbc:postgresql://localhost:1/none");

    @Test
    void initRequiresJdbcUrl() {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final SqlPlugin plugin = new SqlPlugin();
            assertThrows(IllegalStateException.class,
                    () -> plugin.init(new SimplePluginContext("s", Map.of(), scheduler)));
        }
    }

    @Test
    void aQueryBeforeInitIsRefusedByName() {
        final SqlPlugin plugin = new SqlPlugin();
        final IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> plugin.query(new QuerySpec("q", FieldMap.empty(), 10)));
        assertEquals("sql plugin used before init()", refused.getMessage());
    }

    @Test
    void executeRejectsAnUnknownCommand() {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final SqlPlugin plugin = started(scheduler);
            final String[] rejectCode = {null};
            plugin.execute(new CommandRequest("nope", UUID.randomUUID(), FieldMap.empty(), Map.of(),
                    Duration.ofSeconds(1)), new CommandCallback() {
                        @Override
                        public void ack() {
                        }

                        @Override
                        public void result(final FieldMap payload) {
                        }

                        @Override
                        public void reject(final String code, final String message, final List<FieldError> errors) {
                            rejectCode[0] = code;
                        }
                    });
            assertEquals("NO_SUCH_COMMAND", rejectCode[0]);
        }
    }

    @Test
    void queryRejectsAnUnknownRef() {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final SqlPlugin plugin = started(scheduler);
            assertThrows(IllegalStateException.class,
                    () -> plugin.query(new QuerySpec("nope", FieldMap.empty(), 10)));
        }
    }

    @Test
    void subscribeRequiresAQuerySourceOption() {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final SqlPlugin plugin = started(scheduler);
            final TableSpec table = new TableSpec("t", List.of("k"),
                    TableSchema.of(TableSchema.column("k", FieldType.STRING)), Map.of());
            assertThrows(IllegalStateException.class, () -> plugin.subscribe(table, new NoopListener()));
        }
    }

    private static SqlPlugin started(final VirtualThreadScheduler scheduler) {
        final SqlPlugin plugin = new SqlPlugin();
        plugin.init(new SimplePluginContext("s", CONFIG, scheduler));
        plugin.start();
        return plugin;
    }

    private static final class NoopListener implements SubscriptionListener {
        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
        }

        @Override
        public void onDelete(final RecordKey key) {
        }

        @Override
        public void onClear() {
        }
    }
}
