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
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/** Runs the reusable plugin TCK against the market simulator (plugin-spi.md §TCK). */
class MarketSimulatorPluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new MarketSimulatorPlugin();
    }

    @Override
    protected CommandRequest commandRequest() {
        return new CommandRequest("sim.ping", UUID.randomUUID(), FieldMap.empty(), Map.of(), Duration.ofSeconds(5));
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("instrumentCount", "20", "ticksPerSecond", "200", "updatesPerTick", "10");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("prices", List.of(MarketSimulatorPlugin.COL_SYMBOL));
    }
}
