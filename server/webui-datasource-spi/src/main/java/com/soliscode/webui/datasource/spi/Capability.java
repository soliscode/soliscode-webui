/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

/**
 * Interaction shapes a {@link DataSourcePlugin} can host (ADR-0009). A plugin declares its
 * supported capabilities in its {@link PluginDescriptor}; the host routes only declared
 * capabilities, and metadata referencing an undeclared one is rejected at publish time.
 *
 * <p>M1.5 implements {@link #SUBSCRIBE}; {@link #QUERY} and {@link #COMMAND} arrive with the
 * Plugin Host (plugin-spi.md, M3/M5) as default methods on {@link DataSourcePlugin}.
 */
public enum Capability {
    /** Streaming subscription: the plugin pushes keyed records to a listener. */
    SUBSCRIBE,
    /**
     * Point-in-time materialisation: the plugin answers {@code snapshot} and holds nothing (ADR-0035
     * §4). The FRAMEWORK re-materialises on a trigger and diffs against what it already holds, so the
     * client cannot tell a pull source from a push one.
     *
     * <p>Declaring this is NOT the same as implementing {@code snapshot}. Every subscribe source may
     * implement it — it has always been the adjunct that serves the snapshot service — so pull-ness
     * could never be inferred from the method without silently re-routing every existing source. This
     * capability says the plugin is willing to be DRIVEN that way, and a table then chooses it.
     */
    SNAPSHOT,
    /** On-demand, paged query. */
    QUERY,
    /** Command execution with an ack/result lifecycle (L4/L5). */
    COMMAND
}
