/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Resource-level RBAC authz matrix (M2 task 11 AC): the {@code prices} table requires the
 * {@code trader} role, validated end to end against the in-process OIDC mock (roles come from the
 * token's {@code realm_access.roles}). A subscribe is accepted only when the role intersects.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SwpRbacIntegrationTest {

    private static final String ISSUER = "https://idp.test/realms/webui";
    private static final String AUDIENCE = "webui-api";
    private static final MockOidc IDP = createIdp();
    private static final int SUB = 7;

    @LocalServerPort
    private int port;

    private static MockOidc createIdp() {
        try {
            return new MockOidc(ISSUER);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add("webui.oidc.issuer", () -> ISSUER);
        registry.add("webui.oidc.audience", () -> AUDIENCE);
        registry.add("webui.oidc.jwks-uri", SwpRbacIntegrationTest::jwks);
        registry.add("webui.rbac.tables.prices", () -> "trader"); // prices requires the trader role
    }

    private static String jwks() {
        try {
            return IDP.jwksUri().toString();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopIdp() {
        IDP.close();
    }

    private String token(final List<String> roles) throws Exception {
        return IDP.mint("u-1", "user", roles, AUDIENCE, Instant.now().plus(Duration.ofMinutes(5)));
    }

    private SwpFrame subscribeAs(final List<String> roles, final MsgType expect) throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(token(roles), null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            client.subscribe(SUB);
            return client.await(expect, 5_000);
        } finally {
            client.close();
        }
    }

    @Test
    void aRoleThatIntersectsRequiredRolesMaySubscribe() throws Exception {
        assertNotNull(subscribeAs(List.of("trader"), MsgType.MSG_TYPE_SUBSCRIBED),
                "trader is entitled to prices");
        assertNotNull(subscribeAs(List.of("trader", "viewer"), MsgType.MSG_TYPE_SUBSCRIBED),
                "a superset of roles is entitled");
    }

    @Test
    void aRoleThatDoesNotIntersectIsRejectedUnauthorized() throws Exception {
        final SwpFrame reject = subscribeAs(List.of("viewer"), MsgType.MSG_TYPE_SUBSCRIBE_REJECT);
        assertNotNull(reject, "viewer must be rejected");
        assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                ((SubscribeReject) reject.payload()).getCode());
    }

    @Test
    void noRolesIsRejected() throws Exception {
        assertNotNull(subscribeAs(List.of(), MsgType.MSG_TYPE_SUBSCRIBE_REJECT),
                "an authenticated user with no roles is not entitled to a role-gated table");
    }
}
