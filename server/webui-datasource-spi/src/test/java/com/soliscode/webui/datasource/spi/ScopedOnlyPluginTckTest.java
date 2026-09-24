package com.soliscode.webui.datasource.spi;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.tck.AbstractDataSourcePluginTck;

/**
 * The regression suite for #209: the TCK run against a plugin that overrides <strong>only</strong> the
 * scoped {@code subscribe}.
 *
 * <p>Before #209 every inherited SUBSCRIBE case errored here with
 * {@code UnsupportedOperationException: SUBSCRIBE not supported}, because the kit called the unscoped
 * overload — a call path {@code SourceRuntime} never makes.
 *
 * <p>It is also the only suite in the tree with a NON-EMPTY {@code scopeParams()}, and the plugin REQUIRES
 * that scope on both its paths. So the inherited cases are themselves the falsifier: drop the scope at any
 * of the kit's four scoped call sites and the case using it goes red here, while everywhere else the scope
 * is empty and passing it or dropping it is indistinguishable.
 */
class ScopedOnlyPluginTckTest extends AbstractDataSourcePluginTck {

    private static final FieldMap SCOPE =
            FieldMap.builder().string(ScopedOnlyPlugin.PARAM_VENUE, "XLON").build();

    @Override
    protected DataSourcePlugin createPlugin() {
        return new ScopedOnlyPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of();
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("venues", List.of("venue", "id"));
    }

    @Override
    protected FieldMap scopeParams() {
        return SCOPE;
    }

    @Override
    protected boolean providesSnapshot() {
        return true;
    }

}
