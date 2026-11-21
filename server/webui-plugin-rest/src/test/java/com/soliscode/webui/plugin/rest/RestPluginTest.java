/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.rest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.QueryCursor;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WireMock coverage of the REST plugin's JSON parsing, query-string building, and error paths. */
class RestPluginTest {

    private static WireMockServer wireMock;
    private VirtualThreadScheduler scheduler;
    private RestPlugin plugin;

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
    void setUp() {
        wireMock.resetAll();
        scheduler = new VirtualThreadScheduler();
        plugin = new RestPlugin();
        plugin.init(new SimplePluginContext("rest", Map.ofEntries(
                Map.entry("baseUrl", wireMock.baseUrl()),
                Map.entry("query.data.url", "/data"),
                Map.entry("query.search.url", "/search"),
                Map.entry("query.bad.url", "/bad"),
                Map.entry("query.garbage.url", "/garbage"),
                Map.entry("query.notarray.url", "/notarray"),
                Map.entry("query.bigint.url", "/bigint"),
                Map.entry("query.hostile.url", "/hostile"),
                Map.entry("query.evil.url", "http://localhost:1/evil"),
                Map.entry("command.act.url", "/act"),
                Map.entry("command.trace.url", "/trace"),
                Map.entry("command.fail.url", "/fail")), scheduler));
        plugin.start();
    }

    @AfterEach
    void tearDown() {
        plugin.stop();
        scheduler.close();
    }

    @Test
    void aPluginUsedOutOfOrderIsRefusedByName() {
        final RestPlugin fresh = new RestPlugin();
        final QuerySpec spec = new QuerySpec("data", FieldMap.empty(), 10);
        assertEquals("rest plugin used before init()",
                assertThrows(IllegalStateException.class, () -> fresh.query(spec)).getMessage());
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            fresh.init(new SimplePluginContext("r", Map.of("query.data.url", "http://localhost:1/data"), scheduler));
            assertEquals("rest plugin used before start()",
                    assertThrows(IllegalStateException.class, () -> fresh.query(spec)).getMessage());
        }
    }

    @Test
    void queryParsesEachJsonType() {
        wireMock.stubFor(get(urlPathEqualTo("/data")).willReturn(okJson(
                "[{\"s\":\"hi\",\"i\":7,\"d\":1.5,\"b\":true,\"nested\":{\"x\":1},\"nil\":null}]")));
        final List<FieldMap> rows = drain(new QuerySpec("data", FieldMap.empty(), 10));
        assertEquals(1, rows.size());
        final FieldMap row = rows.get(0);
        assertEquals("hi", row.getString("s"));
        assertEquals(7L, row.getLong("i"));
        assertEquals(1.5, row.getDouble("d"));
        assertEquals(true, row.getBool("b"));
        assertTrue(row.getString("nested").contains("\"x\""), "nested JSON is carried as text");
        assertEquals(null, row.get("nil"), "a JSON null column is omitted");
    }

    @Test
    void queryAppendsParamsAsQueryString() {
        wireMock.stubFor(get(urlPathEqualTo("/search")).withQueryParam("q", equalTo("X"))
                .willReturn(okJson("[]")));
        drain(new QuerySpec("search", FieldMap.builder().string("q", "X").int64("n", 5).build(), 10));
        wireMock.verify(getRequestedFor(urlPathEqualTo("/search"))
                .withQueryParam("q", equalTo("X")).withQueryParam("n", equalTo("5")));
    }

    @Test
    void queryRejectsANon2xxResponse() {
        wireMock.stubFor(get(urlPathEqualTo("/bad")).willReturn(aResponse().withStatus(500)));
        assertThrows(IllegalStateException.class, () -> drain(new QuerySpec("bad", FieldMap.empty(), 10)));
    }

    @Test
    void queryRejectsInvalidJson() {
        wireMock.stubFor(get(urlPathEqualTo("/garbage")).willReturn(aResponse().withStatus(200).withBody("not json")));
        assertThrows(IllegalStateException.class, () -> drain(new QuerySpec("garbage", FieldMap.empty(), 10)));
    }

    @Test
    void queryRejectsAnUnknownRef() {
        assertThrows(IllegalStateException.class, () -> plugin.query(new QuerySpec("nope", FieldMap.empty(), 10)));
    }

    @Test
    void queryRejectsANonArrayBody() {
        wireMock.stubFor(get(urlPathEqualTo("/notarray")).willReturn(okJson("{\"not\":\"an array\"}")));
        assertThrows(IllegalStateException.class, () -> drain(new QuerySpec("notarray", FieldMap.empty(), 10)));
    }

    @Test
    void queryCarriesAnOversizeIntegerAsDecimal() {
        final String big = "123456789012345678901234567890";
        wireMock.stubFor(get(urlPathEqualTo("/bigint")).willReturn(okJson("[{\"big\":" + big + "}]")));
        final List<FieldMap> rows = drain(new QuerySpec("bigint", FieldMap.empty(), 10));
        assertEquals(new BigDecimal(big), rows.get(0).getDecimal("big"));
    }

    @Test
    void queryReadsAnExponentAsAFloatSoNoScaleReachesARow() {
        // Thirteen characters whose plain string, as a decimal, would be two billion (#200).
        wireMock.stubFor(get(urlPathEqualTo("/hostile")).willReturn(okJson(
                "[{\"tiny\":1E-2000000000,\"huge\":1e2000000000,\"neg\":-1E-2000000000}]")));
        final FieldMap row = drain(new QuerySpec("hostile", FieldMap.empty(), 10)).get(0);
        assertEquals(0.0, row.get("tiny"));
        assertEquals(Double.POSITIVE_INFINITY, row.get("huge"));
        assertEquals(-0.0, row.get("neg"));
    }

    @Test
    void queryKeepsAnIntegerAtTheNumberBoundAsAScaleZeroDecimal() {
        final String digits = "9".repeat(RestPlugin.MAX_NUMBER_TEXT);
        wireMock.stubFor(get(urlPathEqualTo("/hostile")).willReturn(okJson("[{\"n\":" + digits + "}]")));
        final BigDecimal value = drain(new QuerySpec("hostile", FieldMap.empty(), 10)).get(0).getDecimal("n");
        assertEquals(new BigDecimal(digits), value);
        // Guards a change of node type only: BigIntegerNode.decimalValue() is scale 0 too, so scale 0
        // "by construction" rests on BigDecimal(BigInteger) itself, not on this line.
        assertEquals(0, value.scale());
    }

    @Test
    void queryRefusesAResponseWithANumberPastTheBound() {
        final String digits = "9".repeat(RestPlugin.MAX_NUMBER_TEXT + 1);
        wireMock.stubFor(get(urlPathEqualTo("/hostile")).willReturn(okJson("[{\"n\":" + digits + "}]")));
        assertEquals("invalid JSON response", assertThrows(IllegalStateException.class,
                () -> drain(new QuerySpec("hostile", FieldMap.empty(), 10))).getMessage());
    }

    @Test
    void queryRejectsAnEndpointThatEscapesTheOrigin() {
        assertThrows(IllegalStateException.class, () -> plugin.query(new QuerySpec("evil", FieldMap.empty(), 10)));
    }

    @Test
    void commandForwardsAllowlistedTraceHeaders() {
        wireMock.stubFor(post(urlPathEqualTo("/trace")).willReturn(okJson("{}")));
        final CommandRequest command = new CommandRequest("trace", UUID.randomUUID(),
                FieldMap.empty(), Map.of("traceparent", "00-abc-def-01", "x-evil", "drop"), Duration.ofSeconds(5));
        plugin.execute(command, new CapturingCallback());
        wireMock.verify(postRequestedFor(urlPathEqualTo("/trace"))
                .withHeader("traceparent", equalTo("00-abc-def-01")));
    }

    @Test
    void commandPostsJsonBodyAndReturnsResult() {
        wireMock.stubFor(post(urlPathEqualTo("/act")).withRequestBody(equalToJson("{\"amount\":3}"))
                .willReturn(okJson("{\"ok\":true}")));
        final CapturingCallback callback = new CapturingCallback();
        plugin.execute(command("act"), callback);
        assertTrue(callback.acked);
        assertEquals(true, callback.result.getBool("ok"));
        wireMock.verify(postRequestedFor(urlPathEqualTo("/act")).withRequestBody(equalToJson("{\"amount\":3}")));
    }

    @Test
    void commandRejectsANon2xxResponse() {
        wireMock.stubFor(post(urlPathEqualTo("/fail")).willReturn(aResponse().withStatus(422)));
        final CapturingCallback callback = new CapturingCallback();
        plugin.execute(command("fail"), callback);
        assertEquals("HTTP_422", callback.rejectCode);
    }

    @Test
    void commandRejectsAnUnknownCommand() {
        final CapturingCallback callback = new CapturingCallback();
        plugin.execute(command("nope"), callback);
        assertEquals("NO_SUCH_COMMAND", callback.rejectCode);
    }

    private List<FieldMap> drain(final QuerySpec spec) {
        final List<FieldMap> rows = new ArrayList<>();
        try (QueryCursor cursor = plugin.query(spec)) {
            List<FieldMap> page = cursor.nextPage();
            while (!page.isEmpty()) {
                rows.addAll(page);
                page = cursor.nextPage();
            }
        }
        return rows;
    }

    private static CommandRequest command(final String id) {
        return new CommandRequest(id, UUID.randomUUID(), FieldMap.builder().int64("amount", 3).build(),
                Map.of(), Duration.ofSeconds(5));
    }

    private static final class CapturingCallback implements CommandCallback {
        private boolean acked;
        private FieldMap result;
        private String rejectCode;

        @Override
        public void ack() {
            acked = true;
        }

        @Override
        public void result(final FieldMap payload) {
            result = payload;
        }

        @Override
        public void reject(final String code, final String message, final List<FieldError> errors) {
            rejectCode = code;
        }
    }
}
