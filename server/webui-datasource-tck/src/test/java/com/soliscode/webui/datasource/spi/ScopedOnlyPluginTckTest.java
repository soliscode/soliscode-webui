/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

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

    /**
     * The scope asked with. {@code tick} is spelled at scale 2 while the plugin's rows carry scale 1
     * (#210): the kit must compare by {@code ScopeValues.matches}, and mutating it to
     * {@code Objects.equals} reddens both scoped-row cases on exactly this param.
     */
    private static final FieldMap SCOPE = FieldMap.builder()
            .string(ScopedOnlyPlugin.PARAM_VENUE, "XLON")
            .decimal(ScopedOnlyPlugin.PARAM_TICK, new BigDecimal("0.50"))
            .build();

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
        // Both params are KEY columns, as ADR-0035 section 3 requires of a scoped table, so
        // `snapshotRowsAreWellFormed` also checks the rows carry them.
        return TableSpec.of("venues", List.of("venue", "tick", "id"));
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
