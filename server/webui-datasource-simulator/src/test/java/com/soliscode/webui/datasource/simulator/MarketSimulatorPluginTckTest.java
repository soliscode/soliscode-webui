package com.soliscode.webui.datasource.simulator;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;

/** Runs the reusable plugin TCK against the market simulator (plugin-spi.md §TCK). */
class MarketSimulatorPluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new MarketSimulatorPlugin();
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
