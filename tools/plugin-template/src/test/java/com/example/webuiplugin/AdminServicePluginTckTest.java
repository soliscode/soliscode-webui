package com.example.webuiplugin;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;

/**
 * The reusable conformance suite, run against your plugin.
 *
 * <p>It pins what the host relies on and cannot check per call: lifecycle idempotence, that delivery
 * ceases and does not resume after {@code stop()} (an in-flight run may finish — the kit drains first),
 * listener ordering per key, and error containment. Subclass it for every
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

    // `providesSnapshot()` is deliberately NOT overridden, although this plugin's whole job is
    // `snapshot`. Since #209 the gate would let it run -- but `AdminServicePlugin.snapshot` is a
    // skeleton that returns ZERO rows, and `snapshotRowsAreWellFormed` asserts inside its row loop, so
    // the case would be vacuously green forever: a claim of coverage that does not exist, which is
    // worse than the gap. Turn it on in the same commit that makes `snapshot` return real rows, and
    // supply a `scopeParams()` with the `venue` those rows are under.
}
