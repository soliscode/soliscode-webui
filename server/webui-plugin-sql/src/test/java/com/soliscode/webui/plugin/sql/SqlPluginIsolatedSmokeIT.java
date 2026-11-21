/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/**
 * The load-bearing packaging IT for the SQL plugin (#46): it drives the plugin THROUGH the shaded jar's
 * isolated child-first classloader against a real PostgreSQL, so it exercises the DriverManager-under-
 * isolation path that {@link SqlPlugin} registers its bundled driver for. Deleting that registration makes
 * this test fail ("No suitable driver") — unlike the discoverability IT and the non-isolated Testcontainers
 * tests (where PostgreSQL is on the app classpath), which would still pass.
 */
@Testcontainers
class SqlPluginIsolatedSmokeIT {

    @Container
    @SuppressWarnings("resource")
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @Test
    void theShadedPluginConnectsThroughItsBundledDriverUnderIsolation(@TempDir final Path pluginDir)
            throws Exception {
        final Path jar = shadedPluginJar();
        Files.copy(jar, pluginDir.resolve(jar.getFileName()));
        final DiscoveredPlugin discovered =
                PluginDiscovery.discover(pluginDir).find("soliscode.sql").orElseThrow();
        final DataSourcePlugin plugin = discovered.asDataSource();
        assertNotSame(getClass().getClassLoader(), plugin.getClass().getClassLoader(),
                "the plugin runs in the isolated child-first classloader (the path the fix is for)");

        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            plugin.init(new SimplePluginContext("sql-smoke", Map.of(
                    "jdbcUrl", POSTGRES.getJdbcUrl(),
                    "username", POSTGRES.getUsername(),
                    "password", POSTGRES.getPassword()), scheduler));
            plugin.start();
            // A trivial query needing no seeded table: reaching the row proves the isolated plugin found its
            // bundled JDBC driver and opened a connection.
            final TableSpec table = new TableSpec("smoke", List.of("id"),
                    TableSchema.of(TableSchema.column("id", FieldType.STRING)),
                    Map.of("query", "SELECT 'ok' AS id"));
            final Set<RecordKey> keys = new HashSet<>();
            try (SnapshotResult snapshot = plugin.snapshot(table, SnapshotRequest.of(10))) {
                snapshot.rows().forEachRemaining(row -> keys.add(row.getKey()));
            }
            assertEquals(Set.of(RecordKey.of("ok")), keys,
                    "the isolated shaded plugin connected via its bundled driver and returned the row");
            plugin.stop();
        }
    }

    private static Path shadedPluginJar() throws IOException {
        final List<Path> jars;
        try (Stream<Path> files = Files.list(Path.of("target"))) {
            jars = files.filter(p -> p.getFileName().toString().endsWith("-plugin.jar")).toList();
        }
        assertEquals(1, jars.size(),
                "expected exactly one *-plugin.jar in target/ (stale jar? run mvn clean): " + jars);
        return jars.get(0);
    }
}
