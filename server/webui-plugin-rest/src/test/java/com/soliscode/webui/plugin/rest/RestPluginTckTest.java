/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.rest;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * Runs the reusable plugin TCK against {@link RestPlugin} over WireMock: QUERY, COMMAND, and the
 * snapshot suites over a SCOPED, templated pull table (#318), so {@code snapshotRowsBelongToTheScopeAskedFor}
 * runs against rows whose param column the plugin stamped.
 */
class RestPluginTckTest extends AbstractDataSourcePluginTck {

    private static WireMockServer wireMock;

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(options().dynamicPort());
        wireMock.start();
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @BeforeEach
    void stubEndpoints() {
        wireMock.resetAll();
        wireMock.stubFor(get(urlPathEqualTo("/items")).willReturn(okJson(
                "[{\"id\":\"A\",\"v\":1},{\"id\":\"B\",\"v\":2},{\"id\":\"C\",\"v\":3},"
                + "{\"id\":\"D\",\"v\":4},{\"id\":\"E\",\"v\":5}]")));
        wireMock.stubFor(post(urlPathEqualTo("/act")).willReturn(okJson("{\"status\":\"ok\"}")));
        // The scoped table's rows omit runId: the plugin stamps it from the path, and the TCK checks it.
        wireMock.stubFor(get(urlPathEqualTo("/runs/R1/agents")).willReturn(okJson(
                "[{\"agentId\":\"a\",\"fills\":1},{\"agentId\":\"b\",\"fills\":2}]")));
    }

    @Override
    protected DataSourcePlugin createPlugin() {
        return new RestPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of(
                "baseUrl", wireMock.baseUrl(),
                "query.items.url", "/items",
                "table.agents.url", "/runs/{runId}/agents",
                "command.act.url", "/act");
    }

    @Override
    protected TableSpec table() {
        // A pull table scoped by runId, which is a key column as TableParams requires.
        return new TableSpec("agents", List.of("runId", "agentId"), TableSchema.of(
                TableSchema.column("runId", FieldType.STRING), TableSchema.column("agentId", FieldType.STRING)),
                Map.of(), List.of(TableSpec.Param.of("runId")), TableSpec.Feed.polled(Duration.ZERO));
    }

    @Override
    protected FieldMap scopeParams() {
        return FieldMap.builder().string("runId", "R1").build();
    }

    @Override
    protected boolean providesSnapshot() {
        return true;
    }

    @Override
    protected QuerySpec querySpec() {
        return new QuerySpec("items", FieldMap.empty(), 2);
    }

    @Override
    protected CommandRequest commandRequest() {
        return new CommandRequest("act", UUID.randomUUID(), FieldMap.empty(), Map.of(), Duration.ofSeconds(5));
    }
}
