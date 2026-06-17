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

    /** Instantiate and start a source, supervising its lifecycle and health. */
    SourceHandle startSource(SourceDefinition definition);

    /** Stop a running source and drop it. */
    void stopSource(String sourceId);

    /** A snapshot of every running source's id and supervision state. */
    Collection<SourceStatus> status();
}
