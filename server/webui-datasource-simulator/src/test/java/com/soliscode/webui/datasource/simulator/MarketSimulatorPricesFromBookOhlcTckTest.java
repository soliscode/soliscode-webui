/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/**
 * Runs the plugin TCK against {@code ohlc-bars} with {@code pricesFromBook} on (#302) and more instruments than
 * the book models, so BOTH producers feed the listener: the model's feed for the first three symbols and
 * the walk for the rest (per-key delivery, listener failures).
 */
class MarketSimulatorPricesFromBookOhlcTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new MarketSimulatorPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("instrumentCount", "8", "bookInstruments", "3", "pricesFromBook", "true",
                "ticksPerSecond", "200", "updatesPerTick", "4", "bookDepth", "4", "barIntervalMs", "50");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of(MarketSimulatorPlugin.OHLC_TABLE, List.of(MarketSimulatorPlugin.COL_SYMBOL));
    }
}
