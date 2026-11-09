package com.soliscode.webui.datasource.spi;

import java.util.Objects;

/**
 * Semantic version for plugins and the SPI itself (plugin-spi.md §SPI versioning). Host load
 * policy: a plugin built against SPI {@code major.minor} loads on a host whose SPI has the same
 * major and a {@code >=} minor — additive evolution stays compatible, breaking changes bump major.
 */
public record Version(int major, int minor, int patch) {

    public Version {
        if (major < 0 || minor < 0 || patch < 0) {
            throw new IllegalArgumentException("version components must be non-negative");
        }
    }

    public static Version of(final int major, final int minor, final int patch) {
        return new Version(major, minor, patch);
    }

    /** Parses {@code "major.minor.patch"}. */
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
