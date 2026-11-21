/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Per-plugin reconciliation oracle (plugin-spi.md): with the test owning the PostgreSQL backend, assert
 * that live inserts/updates/deletes reach the SUBSCRIBE stream and that a snapshot reflects the current
 * table — the controlled check the generic TCK cannot perform.
 */
@Testcontainers
class SqlPluginReconciliationTest {

    @Container
    @SuppressWarnings("resource")
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private VirtualThreadScheduler scheduler;
    private SqlPlugin plugin;

    @BeforeEach
    void setUp() throws SQLException {
        exec("DROP TABLE IF EXISTS quotes");
        exec("CREATE TABLE quotes (symbol VARCHAR PRIMARY KEY, last NUMERIC, qty BIGINT, "
                + "created TIMESTAMP DEFAULT now())");
        exec("INSERT INTO quotes (symbol, last, qty) VALUES ('A', 1.00, 1), ('B', 2.00, 2), ('C', 3.00, 3)");
        scheduler = new VirtualThreadScheduler();
        plugin = new SqlPlugin();
        plugin.init(new SimplePluginContext("sql-source", Map.of(
                "jdbcUrl", POSTGRES.getJdbcUrl(),
                "username", POSTGRES.getUsername(),
                "password", POSTGRES.getPassword(),
                "pollIntervalMs", "100",
                "query.bad", "SELECT * FROM does_not_exist"), scheduler));
        plugin.start();
    }

    @AfterEach
    void tearDown() {
        plugin.stop();
        scheduler.close();
    }

    @Test
    void liveInsertUpdateDeleteReachTheSubscription() throws SQLException {
        final MaterializingListener listener = new MaterializingListener();
        final Subscription subscription = plugin.subscribe(table(), listener);
        try {
            assertTrue(listener.await(() -> listener.size() == 3, 5_000), "expected the three seeded rows");

            exec("INSERT INTO quotes VALUES ('D', 4.00, 4)");
            exec("UPDATE quotes SET last = 9.99 WHERE symbol = 'A'");
            exec("DELETE FROM quotes WHERE symbol = 'B'");

            assertTrue(listener.await(() ->
                            listener.has("D")
                            && !listener.has("B")
                            && listener.has("A")
                            && new BigDecimal("9.99").compareTo(listener.decimalOf("A", "last")) == 0,
                    5_000), "the live insert/update/delete must reach the subscription");
            assertTrue(listener.longOf("A", "created") > 0,
                    "a TIMESTAMP column is carried as epoch micros");
        } finally {
            subscription.close();
        }
    }

    @Test
    void pollFailureDegradesHealth() {
        final TableSpec bad = new TableSpec("bad", List.of("symbol"),
                TableSchema.of(TableSchema.column("symbol", FieldType.STRING)),
                Map.of("query", "SELECT symbol FROM does_not_exist"));
        final Subscription subscription = plugin.subscribe(bad, new MaterializingListener());
        try {
            assertTrue(awaitHealthDegraded(5_000), "a failing poll must degrade health");
        } finally {
            subscription.close();
        }
    }

    @Test
    void queryFailurePropagatesWithoutLeaking() {
        assertThrows(IllegalStateException.class,
                () -> plugin.query(new QuerySpec("bad", FieldMap.empty(), 10)));
    }

    private boolean awaitHealthDegraded(final long timeoutMillis) {
        final long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (plugin.health().state() == HealthStatus.State.DEGRADED) {
                return true;
            }
            Thread.onSpinWait();
        }
        return plugin.health().state() == HealthStatus.State.DEGRADED;
    }

    @Test
    void snapshotReflectsTheCurrentTable() throws SQLException {
        exec("DELETE FROM quotes WHERE symbol = 'C'");
        final Set<RecordKey> keys = new HashSet<>();
        try (SnapshotResult snapshot = plugin.snapshot(table(), SnapshotRequest.of(1_000))) {
            snapshot.rows().forEachRemaining(row -> keys.add(row.getKey()));
        }
        assertEquals(Set.of(RecordKey.of("A"), RecordKey.of("B")), keys, "snapshot must reflect the deletion of C");
    }

    private static TableSpec table() {
        return new TableSpec("quotes", List.of("symbol"), TableSchema.of(
                TableSchema.column("symbol", FieldType.STRING),
                TableSchema.column("last", FieldType.DECIMAL),
                TableSchema.column("qty", FieldType.INT64),
                TableSchema.column("created", FieldType.TIMESTAMP)),
                Map.of("query", "SELECT symbol, last, qty, created FROM quotes"));
    }

    private static void exec(final String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Maintains the live keyed state and lets a test await a condition over it. */
    private static final class MaterializingListener implements SubscriptionListener {

        private final Map<RecordKey, FieldMap> state = new ConcurrentHashMap<>();
        private final Object monitor = new Object();

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            state.put(key, fields);
            signal();
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
            state.merge(key, changed, FieldMap::merge);
            signal();
        }

        @Override
        public void onDelete(final RecordKey key) {
            state.remove(key);
            signal();
        }

        @Override
        public void onClear() {
            state.clear();
            signal();
        }

        private void signal() {
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }

        boolean await(final BooleanSupplier condition, final long timeoutMillis) {
            final long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
            synchronized (monitor) {
                while (!condition.getAsBoolean()) {
                    final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
                    if (remaining <= 0) {
                        return false;
                    }
                    try {
                        monitor.wait(remaining);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return true;
            }
        }

        int size() {
            return state.size();
        }

        boolean has(final String symbol) {
            return state.containsKey(RecordKey.of(symbol));
        }

        BigDecimal decimalOf(final String symbol, final String column) {
            return state.get(RecordKey.of(symbol)).getDecimal(column);
        }

        long longOf(final String symbol, final String column) {
            return state.get(RecordKey.of(symbol)).getLong(column);
        }
    }
}
