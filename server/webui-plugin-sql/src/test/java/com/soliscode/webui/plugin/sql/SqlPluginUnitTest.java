/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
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

    /**
     * A driver may fail with an unchecked exception; the statement and connection must be closed then too, or
     * each such query leaks a connection (#402).
     */
    @Test
    void queryClosesItsConnectionWhenTheDriverThrowsUnchecked() throws SQLException {
        final List<String> closed = new ArrayList<>();
        final PreparedStatement statement = proxy(PreparedStatement.class, (self, method, args) -> {
            switch (method.getName()) {
                case "executeQuery" -> throw new UnsupportedOperationException("driver fault");
                case "close" -> closed.add("statement");
                default -> { }
            }
            return null;
        });
        final Connection connection = proxy(Connection.class, (self, method, args) -> switch (method.getName()) {
            case "prepareStatement" -> statement;
            case "close" -> {
                closed.add("connection");
                yield null;
            }
            default -> null;
        });
        final Driver driver = proxy(Driver.class, (self, method, args) -> switch (method.getName()) {
            case "connect" -> "jdbc:faulty".equals(args[0]) ? connection : null;
            case "acceptsURL" -> "jdbc:faulty".equals(args[0]);
            case "equals" -> self == args[0];
            case "hashCode" -> System.identityHashCode(self);
            default -> null;
        });
        DriverManager.registerDriver(driver);
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final SqlPlugin plugin = new SqlPlugin();
            plugin.init(new SimplePluginContext("s", Map.of("jdbcUrl", "jdbc:faulty", "query.q", "SELECT 1"),
                    scheduler));
            assertThrows(UnsupportedOperationException.class,
                    () -> plugin.query(new QuerySpec("q", FieldMap.empty(), 10)));
            assertEquals(List.of("statement", "connection"), closed);
        } finally {
            DriverManager.deregisterDriver(driver);
        }
    }

    private static <T> T proxy(final Class<T> type, final InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(SqlPluginUnitTest.class.getClassLoader(), new Class<?>[] {type},
                handler));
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
