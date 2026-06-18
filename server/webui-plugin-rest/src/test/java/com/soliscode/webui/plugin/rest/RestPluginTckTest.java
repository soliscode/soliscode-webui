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
import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/** Runs the reusable plugin TCK (QUERY + COMMAND suites) against {@link RestPlugin} over WireMock. */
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
                "command.act.url", "/act");
    }

    @Override
    protected TableSpec table() {
        // unused: RestPlugin does not declare SUBSCRIBE, so the subscribe/snapshot suites are skipped
        return new TableSpec("t", List.of("id"), TableSchema.of(
                TableSchema.column("id", FieldType.STRING)), Map.of());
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
