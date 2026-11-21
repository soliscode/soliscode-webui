/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Optional;

/**
 * Typed, read-only access to a source instance's configuration (plugin-spi.md). For a source defined in
 * metadata, the host resolves {@code ${NAME}} environment placeholders before the plugin sees a value (an
 * unset variable resolves to empty, with a warning); the adapter app takes source config from Spring
 * properties, where Spring's own placeholder resolution applies instead.
 *
 * <p>Validation against a descriptor-declared config schema, and redaction of {@code secret}-marked keys,
 * are planned (plugin-spi.md §"Config schema declaration") but not implemented: values arrive as the
 * operator wrote them, so a plugin must check what it reads and must not log values it treats as secret.
 */
public interface Config {

    /**
     * Looks up a string value.
     *
     * @param key the configuration key, as written in the source's {@code config} block
     * @return the value, or empty if the key is not set
     */
    Optional<String> getString(String key);

    /**
     * Looks up a string value, with a fallback.
     *
     * @param key          the configuration key, as written in the source's {@code config} block
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set
     */
    String getString(String key, String defaultValue);

    /**
     * Looks up an {@code int} value, with a fallback.
     *
     * @param key          the configuration key, as written in the source's {@code config} block
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set or its value does not parse
     */
    int getInt(String key, int defaultValue);

    /**
     * Looks up a {@code long} value, with a fallback.
     *
     * @param key          the configuration key, as written in the source's {@code config} block
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set or its value does not parse
     */
    long getLong(String key, long defaultValue);

    /**
     * Looks up a {@code double} value, with a fallback.
     *
     * @param key          the configuration key, as written in the source's {@code config} block
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set or its value does not parse
     */
    double getDouble(String key, double defaultValue);

    /**
     * Looks up a {@code boolean} value, with a fallback.
     *
     * @param key          the configuration key, as written in the source's {@code config} block
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set; the reference {@code MapConfig}
     *         reads any set value other than {@code true} (ignoring case) as {@code false}
     */
    boolean getBool(String key, boolean defaultValue);
}
