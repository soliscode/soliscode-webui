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
 * <p>The plugin REQUIRES its scope on both paths, so the inherited cases are themselves the falsifier:
 * drop the scope at any of the kit's <strong>eight</strong> scoped call sites and the case using it goes
 * red here. It is the only suite that can see the <em>six subscribe</em> sites fail — verified by
 * mutation, one error per site. The two {@code snapshot} sites are also visible to
 * {@code FilesystemPluginTckTest}.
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
