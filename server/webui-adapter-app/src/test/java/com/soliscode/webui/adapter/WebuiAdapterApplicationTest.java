/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Context smoke test (server-apps-and-plugins.md §Testing): the adapter assembly loads with autostart
 * off — so no broker is needed — and wires its lifecycle + readiness beans. Readiness is UP because an
 * autostart-off adapter is intentionally idle, not unhealthy.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = "webui.adapter.autostart=false")
class WebuiAdapterApplicationTest {

    @Autowired
    private AdapterHost adapterHost;

    @Autowired
    private AdapterReadinessHealthIndicator readiness;

    @Test
    void contextLoadsWithoutBrokerAndIsIdle() {
        assertThat(adapterHost).isNotNull();
        assertThat(adapterHost.started()).isFalse();
        assertThat(adapterHost.sourceStatus()).isEmpty();
        assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);
    }
}
