/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The shipped default (#389): {@code webui.swp.allowed-origins} is unset, so the check is off and a page on
 * any origin opens a session, as before the check existed; the token is the only check.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
// A fresh context, as the other session tests take: the endpoint reads JVM-wide services, which a cached
// dev context would share with whichever context (an OIDC one, say) started last.
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpOriginDefaultIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

    @Test
    void anyOriginOpensASessionByDefault() throws Exception {
        assertEquals("127.0.0.1", new SourceAddressSockets(port, dataSource)
                .sessionStartAddress(Map.of("Origin", List.of("https://evil.example"))));
    }
}
