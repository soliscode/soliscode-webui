/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.test.datasource.AbstractActionPluginTck;

/**
 * Runs the action-SPI TCK against the market simulator (ADR-0029 §8) — the bundled plugin that
 * services {@code cmd.order}, and so the first to implement both SPIs. It runs the data-source TCK
 * too ({@link MarketSimulatorPluginTckTest}); one class, two conformance suites, one lifecycle.
 */
class MarketSimulatorActionTckTest extends AbstractActionPluginTck {

    @Override
    protected ActionPlugin createPlugin() {
        return new MarketSimulatorPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("instrumentCount", "8", "ticksPerSecond", "5");
    }

    @Override
    protected ActionPlugin.ActionParamsRequest paramsRequest() {
        // A row action on the prices grid over one selected instrument — the case the prefill exists for.
        return new ActionPlugin.ActionParamsRequest(
                "row:panel.prices/view0#row-order", "prices", List.of("SYM0"));
    }

    @Override
    protected CommandRequest commandRequest() {
        return new CommandRequest("cmd.order", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "SYM0").int64("qty", 10L).build(),
                Map.of(), Duration.ofSeconds(5));
    }
}
