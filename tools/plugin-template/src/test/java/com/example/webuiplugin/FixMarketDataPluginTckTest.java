package com.example.webuiplugin;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;

/**
 * The TCK against the PUSH plugin — and the one that matters.
 *
 * <p>Most of the suite is gated on the {@code SUBSCRIBE} capability, so running it only against a
 * pull-only source executes three cases and skips twelve: the listener contracts, per-key ordering and
 * post-{@code stop()} quiescence are never touched, and the suite is green for the wrong reason.
 * This subclass is what actually exercises them.
 *
 * <p>Check the skip count when you adapt this template. A TCK that skips the case you care about looks
 * exactly like one that passes it.
 *
 * <p>It also shows {@code scopeParams()}: since #209 the kit calls the SCOPED {@code subscribe} — the
 * overload the host actually calls — so supply the scope your table is meant to be read with and your
 * parameterised path is tested the way it will run, rather than against an empty scope.
 */
final class FixMarketDataPluginTckTest extends AbstractDataSourcePluginTck {

    @Override
    protected DataSourcePlugin createPlugin() {
        return new FixMarketDataPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of();
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("quotes", List.of("symbol"));
    }

    /** The scope this table is read with. The suite checks the plugin ACCEPTS it, not just that it parses. */
    @Override
    protected FieldMap scopeParams() {
        return FieldMap.builder().string("symbol", "ABC").build();
    }
}
