package com.soliscode.webui.datasource.spi;

import java.util.Optional;

/**
 * Typed, read-only access to a source instance's configuration (plugin-spi.md). Values are already
 * schema-validated and have {@code ${...}} placeholders resolved by the host before the plugin sees
 * them; accessors for {@code secret}-marked keys redact in {@code toString} (host responsibility).
 */
public interface Config {

    /**
     * Looks up a string value.
     *
     * @param key the configuration key, as declared in the source's config schema
     * @return the value, or empty if the key is not set
     */
    Optional<String> getString(String key);

    /**
     * Looks up a string value, with a fallback.
     *
     * @param key          the configuration key, as declared in the source's config schema
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set
     */
    String getString(String key, String defaultValue);

    /**
     * Looks up an {@code int} value, with a fallback.
     *
     * @param key          the configuration key, as declared in the source's config schema
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set
     */
    int getInt(String key, int defaultValue);

    /**
     * Looks up a {@code long} value, with a fallback.
     *
     * @param key          the configuration key, as declared in the source's config schema
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set
     */
    long getLong(String key, long defaultValue);

    /**
     * Looks up a {@code double} value, with a fallback.
     *
     * @param key          the configuration key, as declared in the source's config schema
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set
     */
    double getDouble(String key, double defaultValue);

    /**
     * Looks up a {@code boolean} value, with a fallback.
     *
     * @param key          the configuration key, as declared in the source's config schema
     * @param defaultValue the value to return when the key is not set
     * @return the value, or {@code defaultValue} if the key is not set
     */
    boolean getBool(String key, boolean defaultValue);
}
