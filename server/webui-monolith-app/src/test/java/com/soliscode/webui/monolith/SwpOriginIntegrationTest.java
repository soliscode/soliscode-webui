/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;

import com.soliscode.webui.observability.Metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The {@code Origin} check in the booted server (#389, doc 09 §Browser-side considerations). Requests go
 * as raw HTTP/1.1 over a socket, so no client normalises the path first: the status line is Tomcat's
 * answer. {@code 403} on a foreign {@code Origin} proves the filter runs before {@code WsFilter}; a
 * {@code 101} for a listed or a missing one proves it lets the upgrade through.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "webui.swp.allowed-origins=http://shell.example:4174,https://app.example.com")
@ActiveProfiles("dev")
class SwpOriginIntegrationTest {

    private static final String FOREIGN = "https://evil.example";

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private DataSource dataSource;

    /** The status line's code for a WebSocket upgrade of {@code target}, with {@code origin} unless null. */
    private int upgrade(final String target, final String origin) throws Exception {
        return status("GET " + target + " HTTP/1.1\r\n"
                + "Host: localhost:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + (origin == null ? "" : "Origin: " + origin + "\r\n")
                + "\r\n");
    }

    private int status(final String request) throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5_000);
            final OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            final String line = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.ISO_8859_1)).readLine();
            return Integer.parseInt(line.substring("HTTP/1.1 ".length(), "HTTP/1.1 nnn".length()));
        }
    }

    private double refused() {
        final Counter counter = meters.find(Metrics.SWP_HANDSHAKE_REFUSED)
                .tag(Metrics.TAG_REASON, SwpOriginFilter.REFUSAL_TAG).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void aListedOriginUpgrades() throws Exception {
        assertEquals(101, upgrade("/swp", "http://shell.example:4174"));
        assertEquals(101, upgrade("/swp", "https://app.example.com"));
    }

    @Test
    void noOriginUpgrades() throws Exception {
        assertEquals(101, upgrade("/swp", null));
    }

    @Test
    void aForeignOriginIsRefusedBeforeTheUpgradeAndCounted() throws Exception {
        final double before = refused();
        assertEquals(403, upgrade("/swp", FOREIGN));
        assertEquals(before + 1, refused());
    }

    /** Paths the container maps to the endpoint, sent as written: each reaches the filter too. */
    @Test
    void everyPathTheContainerMapsToTheEndpointIsChecked() throws Exception {
        for (final String target : List.of("/swp;x=1", "/sw%70", "/./swp", "/x/../swp", "/swp?x=1")) {
            assertEquals(101, upgrade(target, null), target + " is upgraded at all");
            assertEquals(403, upgrade(target, FOREIGN), target);
        }
    }

    /** Every request on the path is checked, whatever its Upgrade headers. */
    @Test
    void aForeignNonUpgradeRequestIsRefusedToo() throws Exception {
        assertEquals(403, status("GET /swp HTTP/1.1\r\nHost: localhost\r\nOrigin: " + FOREIGN
                + "\r\nConnection: close\r\n\r\n"));
    }

    @Test
    void twoOriginHeadersAreRefused() throws Exception {
        assertEquals(403, status("GET /swp HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\n"
                + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\nOrigin: https://app.example.com\r\nOrigin: https://app.example.com"
                + "\r\n\r\n"));
    }

    /** A whole session through a listed origin: the check lets the HELLO and everything after it through. */
    @Test
    void aSessionOpensFromAListedOrigin() throws Exception {
        assertEquals("127.0.0.1", new SourceAddressSockets(port, dataSource)
                .sessionStartAddress(Map.of("Origin", List.of("https://app.example.com"))));
    }

    /**
     * The filter covers every endpoint: every path the exporter registers (the classes {@link WebSocketConfig}
     * names, every {@code @ServerEndpoint} bean and every {@code ServerEndpointConfig} bean) is one of the
     * filter's patterns, and none is a template, which the exact pattern would miss.
     */
    @Test
    void theFilterIsMappedToEveryEndpointPath() {
        final Set<String> paths = new HashSet<>();
        final Object named = ReflectionTestUtils.getField(context.getBean(ServerEndpointExporter.class),
                "annotatedEndpointClasses");
        for (final Object type : (Collection<?>) named) {
            paths.add(((Class<?>) type).getAnnotation(ServerEndpoint.class).value());
        }
        for (final String bean : context.getBeanNamesForAnnotation(ServerEndpoint.class)) {
            paths.add(context.findAnnotationOnBean(bean, ServerEndpoint.class).value());
        }
        for (final ServerEndpointConfig config : context.getBeansOfType(ServerEndpointConfig.class).values()) {
            paths.add(config.getPath());
        }
        final FilterRegistrationBean<?> filter = context.getBean("swpOriginFilter", FilterRegistrationBean.class);
        assertEquals(Set.copyOf(filter.getUrlPatterns()), paths);
        assertFalse(paths.stream().anyMatch(p -> p.contains("{")), String.valueOf(paths));
    }
}
