package com.soliscode.webui.plugin.host;

import java.nio.file.Path;
import java.util.Collection;

/**
 * Runs data-source plugins on the adapter tier (plugin-host.md §Public interface): discovers plugin
 * jars, instantiates and supervises one instance per source, and reports status. This slice covers
 * discovery + supervision + status; record ingest, snapshot serving, and demand-driven subscription
 * opening wire in over the following slices.
 */
public interface PluginHost {

    /** Discover plugins under {@code pluginDir} (no instantiation). Replaces any prior set. */
    void loadPlugins(Path pluginDir);

    /**
     * Whether a plugin with this id is registered here (bundled or discovered), whether or not any source
     * runs it. Lets the metadata reconciler tell a source meant for another host from one meant for this
     * host but assigned the wrong {@code adapterGroup} (#327).
     */
    boolean hasPlugin(String pluginId);

    /** Instantiate and start a source, supervising its lifecycle and health. */
    SourceHandle startSource(SourceDefinition definition);

    /** Stop a running source and drop it. */
    void stopSource(String sourceId);

    /**
     * Reconcile the running sources to {@code desired} (ADR-0021 / O7): start added sources, drain + stop
     * removed ones, hot-patch a source whose only change is patchable config keys (see
     * {@link com.soliscode.webui.datasource.spi.PluginDescriptor#patchableConfigKeys()}), and restart a
     * source for any other change (plugin/tables/throttle/singleton, or a non-patchable config key). Each
     * source's action is isolated and time-bounded, so a failing or slow plugin on one source never
     * disturbs another or the host. Returns the per-source outcome; safe to call concurrently (reconciles
     * serialize).
     */
    ReconcileResult reconcile(Collection<SourceDefinition> desired);

    /** A snapshot of every running source's id and supervision state. */
    Collection<SourceStatus> status();
}
