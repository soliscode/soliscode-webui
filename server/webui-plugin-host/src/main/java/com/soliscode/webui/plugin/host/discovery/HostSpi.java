/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.discovery;

import com.soliscode.webui.datasource.spi.Version;

/**
 * The data-source SPI contract version this host implements (plugin-spi.md §SPI versioning). A plugin
 * declares the SPI {@code major.minor} it was built against (jar manifest {@code SolisCode-SPI-Version}
 * and {@link com.soliscode.webui.datasource.spi.PluginDescriptor#spiVersion()}); discovery loads it only
 * if {@link Version#isLoadableOn(Version)} holds against this value — same major, host minor ≥ plugin
 * minor.
 *
 * <p>This tracks the {@code webui-datasource-spi} contract, not the artifact's build version; bump it in
 * lockstep when the SPI evolves (additive → minor, breaking → major).
 */
public final class HostSpi {

    /** The DATA-SOURCE SPI version this host supports (0.2 adds patchable-config / reconfigure, ADR-0021). */
    // 0.3.0 (ADR-0035): `subscribe` gained a scoped overload as a DEFAULT method, and
    // `SubscriptionRequest`/`SnapshotRequest`/`TableSpec`/`PluginDescriptor` gained optional record
    // components — which plugin-spi.md names as the additive path, so this is a MINOR bump and every
    // plugin built against 0.1.0 or 0.2.0 still loads.
    //
    // 0.4.0 (ADR-0035 slice 8): `refuseScope`, another default method. Every older plugin still loads
    // and is simply never asked. The filesystem source DOES use the new surface and so declares 0.4.0;
    // the others still declare what they were built against, which is what demonstrates the policy
    // rather than asserting it. Nothing enforces that pairing — load policy is "same major, host minor
    // >= plugin minor", so a plugin left behind at 0.3.0 while using 0.4.0 surface still loads and no
    // test fails. It is a convention, and this comment is where it is written down.
    //
    // 0.5.0 (ADR-0035 slice 9): `DataSourcePlugin.scopeReleased` and `PluginContext.invalidate`.
    //
    // THE SECOND ONE CHANGES WHAT A LEFT-BEHIND DECLARATION COSTS, and the paragraph above is only
    // true of the first. `refuseScope` is host->plugin: forget the bump and the host never calls it.
    // `invalidate` is plugin->HOST — the plugin calls it — and a plugin jar does not carry the SPI
    // (webui-datasource-spi and webui-common are shade-excluded), so it links against these very
    // classes at runtime. A plugin using 0.5.0 surface while declaring 0.4.0 satisfies the load policy,
    // loads, and then throws NoSuchMethodError at its first call, which the host contains and logs:
    // wired, declared, and silently absent. The refusal at load protects only an HONEST declaration.
    //
    // No plugin in this repo calls `invalidate`, so the hazard is prospective; the first one that does
    // is the one that owes a gate for it.
    //
    // 0.6.0 (#318): `PluginDescriptor.ANY_PARAM` and `supportsParam`, for a plugin whose params are
    // named by its config. Host->plugin in effect (the host reads the descriptor), and it fails closed
    // on an older host: one that predates it treats "*" as a literal param id, matches none, and
    // refuses the source. (ADR-0036's planned `Scheduler.threadFactory` takes the next minor.)
    public static final Version VERSION = Version.of(0, 6, 0);

    /**
     * The ACTION SPI version this host supports (ADR-0029 §8, #148).
     *
     * <p>Separate from {@link #VERSION} because versioning is per interface: a bump to one must not
     * invalidate a plugin's other half. A data-source-only plugin never sees this number, and an
     * action-only plugin never sees the other.
     *
     * <p>1.0.0 (#355): {@code Plugin} and {@code ActionPlugin} moved from {@code …plugin.spi} into
     * {@code …datasource.spi}, which renames the action service file. Breaking, so a new major: a jar
     * declaring 0.1.0 is refused (ADR-0029's #355 amendment).
     */
    public static final Version ACTION_VERSION = Version.of(1, 0, 0);

    private HostSpi() {
    }
}
