/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.rest;

import java.math.BigDecimal;
import java.time.Duration;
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
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A command's {@code {param}} URL and the refusal details passed through from the service's body
 * (#318; server-apps-and-plugins.md §webui-plugin-rest).
 */
class RestCommandTemplateAndRefusalTest {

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
        plugin.init(new SimplePluginContext("rest", Map.of(
                "baseUrl", wireMock.baseUrl(),
                "command.stop.url", "/api/runs/{runId}/stop",
                "command.fail.url", "/api/fail"), scheduler));
        plugin.start();
    }

    @AfterEach
    void tearDown() {
        plugin.stop();
        scheduler.close();
    }

    private Capture execute(final String id, final FieldMap params) {
        final Capture capture = new Capture();
        plugin.execute(new CommandRequest(id, UUID.randomUUID(), params, Map.of(), Duration.ofSeconds(5)), capture);
        return capture;
    }

    private Capture refusedWith(final int status, final String body) {
        wireMock.stubFor(post(urlPathEqualTo("/api/fail")).willReturn(aResponse().withStatus(status).withBody(body)));
        return execute("fail", FieldMap.empty());
    }

    // --- templates -------------------------------------------------------------------------------------

    @Test
    void aTemplatedPathIsFilledAndEncodedAndTheBodyIsUnchanged() {
        wireMock.stubFor(post(urlPathEqualTo("/api/runs/R%201%2Fx/stop")).willReturn(aResponse().withStatus(200)
                .withBody("{\"stopped\":true}")));
        final Capture c = execute("stop", FieldMap.builder().string("runId", "R 1/x").string("reason", "r").build());
        assertEquals(true, c.result.getBool("stopped"));
        wireMock.verify(postRequestedFor(urlEqualTo("/api/runs/R%201%2Fx/stop"))
                .withRequestBody(equalToJson("{\"runId\":\"R 1/x\",\"reason\":\"r\"}")));
    }

    @Test
    void aMissingParamRejectsWithAFieldErrorAndSendsNothing() {
        final Capture c = execute("stop", FieldMap.empty());
        assertEquals(RestPlugin.INVALID_PARAMS, c.code);
        assertEquals(List.of(new FieldError("runId", "required")), c.errors);
        assertFalse(c.acked, "rejected before the request is sent");
        assertEquals(0, wireMock.getAllServeEvents().size());
    }

    @Test
    void aDotSegmentOrAnOutOfBoundDecimalRejectsAsInvalidAndSendsNothing() {
        for (final Object value : List.of("..", ".", "", new BigDecimal("1E-999999999"))) {
            final Capture c = execute("stop", FieldMap.builder().put("runId", value).build());
            assertEquals(RestPlugin.INVALID_PARAMS, c.code, String.valueOf(value));
            assertEquals("runId", c.errors.get(0).field());
        }
        assertEquals(0, wireMock.getAllServeEvents().size());
    }

    @Test
    void aMisconfiguredCommandEndpointRejectsWithAFixedReason() {
        plugin.stop();
        plugin = new RestPlugin();
        plugin.init(new SimplePluginContext("rest", Map.of(
                "baseUrl", wireMock.baseUrl(),
                "command.away.url", "http://localhost:1/api/{runId}",
                "command.bad.url", "/api/{runId"), scheduler));
        plugin.start();
        final Capture away = execute("away", FieldMap.builder().string("runId", "secret-value").build());
        assertEquals(RestPlugin.ENDPOINT_MISCONFIGURED, away.code);
        assertFalse(away.message.contains("secret-value"), "the client's value is not in the reason");
        assertEquals(RestPlugin.ENDPOINT_MISCONFIGURED,
                execute("bad", FieldMap.builder().string("runId", "x").build()).code);
        assertEquals(0, wireMock.getAllServeEvents().size());
    }

    @Test
    void aCommandUrlWithNoHostRejectsWithAFixedReasonRatherThanTheJdksMessage() {
        // `http:///api/{runId}` passes the template rules (the authority is empty); the JDK would then
        // refuse it with a message quoting the expanded URL (code review r2).
        plugin.stop();
        plugin = new RestPlugin();
        plugin.init(new SimplePluginContext("rest", Map.of("command.nohost.url", "http:///api/{runId}"), scheduler));
        plugin.start();
        final Capture c = execute("nohost", FieldMap.builder().string("runId", "secret-value").build());
        assertEquals(RestPlugin.ENDPOINT_MISCONFIGURED, c.code);
    }

    // --- refusals --------------------------------------------------------------------------------------

    @Test
    void aRefusalsCodeMessageAndFieldErrorsPassThrough() {
        final Capture c = refusedWith(409, "{\"code\":\"RUN_NOT_RUNNING\",\"message\":\"run R1 is stopped\","
                + "\"fieldErrors\":[{\"field\":\"runId\",\"message\":\"not running\"}]}");
        assertEquals("RUN_NOT_RUNNING", c.code);
        assertEquals("run R1 is stopped", c.message);
        assertEquals(List.of(new FieldError("runId", "not running")), c.errors);
    }

    @Test
    void errorsIsReadWhenFieldErrorsIsAbsentButNotWhenItIsPresent() {
        assertEquals(List.of(new FieldError("a", "x")),
                refusedWith(400, "{\"errors\":[{\"field\":\"a\",\"message\":\"x\"}]}").errors);
        assertEquals(List.of(),
                refusedWith(400, "{\"fieldErrors\":\"nope\",\"errors\":[{\"field\":\"a\",\"message\":\"x\"}]}").errors);
    }

    @Test
    void eachPartFallsBackOnItsOwn() {
        final Capture badCode = refusedWith(422, "{\"code\":\"has space\",\"message\":\"good\"}");
        assertEquals("HTTP_422", badCode.code);
        assertEquals("good", badCode.message);
        final Capture badMessage = refusedWith(422, "{\"code\":\"OK_CODE\",\"message\":7}");
        assertEquals("OK_CODE", badMessage.code);
        assertEquals(RestPlugin.GENERIC_REFUSAL, badMessage.message);
        assertEquals("HTTP_" + 500, refusedWith(500, "x".repeat(10)).code);
        assertEquals("HTTP_" + 500, refusedWith(500, "[{\"code\":\"X\"}]").code);
        assertEquals("HTTP_" + 500, refusedWith(500, "{\"code\":\"" + "C".repeat(65) + "\"}").code);
    }

    @Test
    void messagesAreCleanedAndBoundedAndEntriesFiltered() {
        final StringBuilder errors = new StringBuilder("[");
        errors.append("{\"field\":\"\",\"message\":\"blank field\"},");
        errors.append("{\"field\":\"").append("f".repeat(129)).append("\",\"message\":\"long field\"},");
        errors.append("{\"field\":\"ok\",\"message\":3},");
        errors.append("{\"field\":\"ctl\\u0007\",\"message\":\"m\"},");
        errors.append("\"not an object\",");
        for (int i = 0; i < 60; i++) {
            errors.append("{\"field\":\"f").append(i).append("\",\"message\":\"").append("m".repeat(2000))
                    .append("\"},");
        }
        errors.setLength(errors.length() - 1);
        errors.append(']');
        final Capture c = refusedWith(400, "{\"message\":\"line1\\nline2\\u0000" + "y".repeat(2000) + "\","
                + "\"fieldErrors\":" + errors + "}");
        assertTrue(c.message.startsWith("line1 line2 "), c.message.substring(0, 20));
        assertEquals(RestPlugin.MAX_MESSAGE, c.message.length());
        assertEquals(RestPlugin.MAX_FIELD_ERRORS, c.errors.size(), "at most 50 accepted entries");
        assertEquals("f0", c.errors.get(0).field(), "malformed entries are skipped, not counted");
        assertTrue(c.errors.stream().allMatch(e -> e.message().length() == RestPlugin.MAX_MESSAGE));
    }

    @Test
    void aCutNeverSplitsASurrogatePair() {
        final String cut = RestPlugin.clean("a".repeat(RestPlugin.MAX_MESSAGE - 1) + "😀");
        assertEquals(RestPlugin.MAX_MESSAGE - 1, cut.length());
    }

    @Test
    void aRefusalWithoutABodyIsTheStatus() {
        final Capture c = refusedWith(422, "");
        assertEquals("HTTP_422", c.code);
        assertEquals(RestPlugin.GENERIC_REFUSAL, c.message);
        assertTrue(c.errors.isEmpty());
    }

    private static final class Capture implements CommandCallback {
        private boolean acked;
        private FieldMap result;
        private String code;
        private String message;
        private List<FieldError> errors;

        @Override
        public void ack() {
            acked = true;
        }

        @Override
        public void result(final FieldMap payload) {
            result = payload;
        }

        @Override
        public void reject(final String rejectCode, final String rejectMessage, final List<FieldError> fieldErrors) {
            code = rejectCode;
            message = rejectMessage;
            errors = fieldErrors;
        }
    }
}
