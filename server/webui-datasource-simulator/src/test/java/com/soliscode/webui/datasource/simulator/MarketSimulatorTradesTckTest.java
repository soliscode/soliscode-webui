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

/** Runs the plugin TCK against the simulator's {@code trades} table (#294). */
class MarketSimulatorTradesTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new MarketSimulatorPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("instrumentCount", "5", "ticksPerSecond", "200", "bookDepth", "4");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of(MarketSimulatorPlugin.TRADES_TABLE,
                List.of(OrderBookMarket.COL_SYMBOL, OrderBookMarket.COL_SLOT));
    }
}
