package com.soliscode.webui.datasource.spi;

import java.util.Optional;

/**
 * Typed, read-only access to a source instance's configuration (plugin-spi.md). Values are already
 * schema-validated and have {@code ${...}} placeholders resolved by the host before the plugin sees
 * them; accessors for {@code secret}-marked keys redact in {@code toString} (host responsibility).
 */
public interface Config {

    Optional<String> getString(String key);

    String getString(String key, String defaultValue);

    int getInt(String key, int defaultValue);

    long getLong(String key, long defaultValue);

    double getDouble(String key, double defaultValue);

    boolean getBool(String key, boolean defaultValue);
}
