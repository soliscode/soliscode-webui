/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Objects;

/**
 * Semantic version for plugins and the SPI itself (plugin-spi.md §SPI versioning). Host load
 * policy: a plugin built against SPI {@code major.minor} loads on a host whose SPI has the same
 * major and a {@code >=} minor — additive evolution stays compatible, breaking changes bump major.
 *
 * @param major the major version; a change here is breaking
 * @param minor the minor version; a change here is additive
 * @param patch the patch version; no effect on load compatibility
 */
public record Version(int major, int minor, int patch) {

    /**
     * Validates the version.
     *
     * @throws IllegalArgumentException if any component is negative
     */
    public Version {
        if (major < 0 || minor < 0 || patch < 0) {
            throw new IllegalArgumentException("version components must be non-negative");
        }
    }

    /**
     * A version from its three components.
     *
     * @param major the major version
     * @param minor the minor version
     * @param patch the patch version
     * @return the version
     * @throws IllegalArgumentException if any component is negative
     */
    public static Version of(final int major, final int minor, final int patch) {
        return new Version(major, minor, patch);
    }

    /**
     * Parses {@code "major.minor.patch"}; whitespace around each component is ignored.
     *
     * @param text the version text, e.g. {@code "1.4.0"}
     * @return the parsed version
     * @throws NullPointerException     if {@code text} is null
     * @throws IllegalArgumentException if {@code text} does not have exactly three components, a component is
     *                                  not an integer ({@link NumberFormatException}), or one is negative
     */
    public static Version parse(final String text) {
        Objects.requireNonNull(text, "text");
        final String[] parts = text.split("\\.", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("expected major.minor.patch, got: " + text);
        }
        return new Version(Integer.parseInt(parts[0].trim()),
                Integer.parseInt(parts[1].trim()),
                Integer.parseInt(parts[2].trim()));
    }

    /**
     * Whether a plugin compiled against {@code this} SPI version can load on a {@code host} SPI
     * version: same major, host minor at least the plugin's.
     *
     * @param host the SPI version of the host the plugin would load on
     * @return {@code true} if the plugin can load on {@code host}
     * @throws NullPointerException if {@code host} is null
     */
    public boolean isLoadableOn(final Version host) {
        Objects.requireNonNull(host, "host");
        return this.major == host.major && host.minor >= this.minor;
    }

    @Override
    public String toString() {
        return major + "." + minor + "." + patch;
    }
}
