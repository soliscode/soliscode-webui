package com.example.webuiplugin;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;

/**
 * The reusable conformance suite, run against your plugin.
 *
 * <p>It pins what the host relies on and cannot check per call: lifecycle idempotence, that no work
 * outlives {@code stop()}, listener ordering per key, and error containment. Subclass it for every
 * plugin you ship — it is cheap, and it is the only place the threading contract is actually enforced.
 */
final class AdminServicePluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new AdminServicePlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("baseUrl", "http://localhost:0");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("venues", List.of("id"));
    }
}
