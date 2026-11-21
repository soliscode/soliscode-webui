/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi.support;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.soliscode.webui.datasource.spi.Config;

/**
 * A {@link Config} over an in-memory string map — the reference config used by the monolith wiring
 * and the plugin TCK until the Metadata Service supplies schema-validated config (M4). Parsing
 * failures fall back to the supplied default rather than throwing, matching lenient host behavior.
 */
public final class MapConfig implements Config {

    private final Map<String, String> values;

    /**
     * A config over a copy of {@code entries}.
     *
     * @param entries the config keys and their raw string values
     * @throws NullPointerException if {@code entries}, or any key or value in it, is null
     */
    public MapConfig(final Map<String, String> entries) {
        this.values = Map.copyOf(Objects.requireNonNull(entries, "entries"));
    }

    /**
     * A config with no keys set, so every lookup returns its default.
     *
     * @return an empty config
     */
    public static MapConfig empty() {
        return new MapConfig(Map.of());
    }

    @Override
    public Optional<String> getString(final String key) {
        return Optional.ofNullable(values.get(key));
    }

    @Override
    public String getString(final String key, final String defaultValue) {
        return values.getOrDefault(key, defaultValue);
    }

    @Override
    public int getInt(final String key, final int defaultValue) {
        final String raw = values.get(key);
        try {
            return raw == null ? defaultValue : Integer.parseInt(raw.trim());
        } catch (final NumberFormatException e) {
            return defaultValue;
        }
    }

    @Override
    public long getLong(final String key, final long defaultValue) {
        final String raw = values.get(key);
        try {
            return raw == null ? defaultValue : Long.parseLong(raw.trim());
        } catch (final NumberFormatException e) {
            return defaultValue;
        }
    }

    @Override
    public double getDouble(final String key, final double defaultValue) {
        final String raw = values.get(key);
        try {
            return raw == null ? defaultValue : Double.parseDouble(raw.trim());
        } catch (final NumberFormatException e) {
            return defaultValue;
        }
    }

    @Override
    public boolean getBool(final String key, final boolean defaultValue) {
        final String raw = values.get(key);
        return raw == null ? defaultValue : Boolean.parseBoolean(raw.trim());
    }
}
