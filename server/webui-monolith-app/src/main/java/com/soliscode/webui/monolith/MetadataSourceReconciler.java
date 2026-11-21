/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.metadata.DeclaredSourceOptions;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.plugin.host.PluginHost;
import com.soliscode.webui.plugin.host.ReconcileResult;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;

/**
 * Drives the Plugin Host's data sources from metadata (ADR-0021 / O7): on each activation it parses the
 * Application Definition's {@code dataSources[]} entries whose {@code adapterGroup} is this host's group
 * into {@link SourceDefinition}s and calls {@link PluginHost#reconcile} — so publishing metadata that adds,
 * removes, or re-configures a source is adopted live (a patchable-only config change is hot-patched, any
 * other change restarts just that source). A source's served {@link TableSpec}s come from the metadata
 * {@code source} tables bound to it; a dataSource in another group (or none) is not this host's concern and
 * is left untouched — so, e.g., the monolith's static {@code tree} table (bound to an out-of-group
 * placeholder source) is served by the app, not a plugin.
 */
final class MetadataSourceReconciler implements MetadataChangeListener {

    private static final Logger LOG = LoggerFactory.getLogger(MetadataSourceReconciler.class);
    private static final Pattern ENV_PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

    private final PluginHost host;
    private final String adapterGroup;
    private final ObjectMapper mapper = new ObjectMapper();
    /**
     * How {@code ${NAME}} is resolved. A seam, because {@code System.getenv} cannot be stubbed and both
     * the resolution and the unresolved-placeholder warning below are otherwise untestable — and there
     * was no test of either anywhere. A parameter on the private static helper would not have reached a
     * test: the whole chain is only enterable through the public constructor.
     */
    private final UnaryOperator<String> env;

    MetadataSourceReconciler(final PluginHost pluginHost, final String group) {
        this(pluginHost, group, System::getenv);
    }

    MetadataSourceReconciler(final PluginHost pluginHost, final String group,
            final UnaryOperator<String> envLookup) {
        this.host = pluginHost;
        this.adapterGroup = group;
        this.env = envLookup;
    }

    @Override
    public void onActivated(final AppDefinition definition) {
        final List<SourceDefinition> desired;
        try {
            desired = parseSources(definition);
        } catch (final RuntimeException e) {
            // The definition already passed publish validation, so this is unexpected; leave sources as-is
            // rather than reconciling to a partial/empty set that would stop a running source.
            LOG.warn("could not parse data sources for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
            return;
        }
        final ReconcileResult result = host.reconcile(desired);
        LOG.info("reconciled sources for {} {} (group={}): started={} stopped={} patched={} restarted={}",
                definition.appId(), definition.version(), adapterGroup, result.started(), result.stopped(),
                result.patched(), result.restarted());
        if (!result.allSucceeded()) {
            // The MESSAGES, not the ids. `ReconcileResult.failed()` is a map to Throwables and nothing
            // read them, so a refusal that went to some trouble to say WHY — which plugin, which
            // param, which table, what to change — arrived as a source id and nothing else. A
            // diagnostic thrown into a value with no reader is the same as no diagnostic, and it is
            // the whole reason a start-time refusal is worth more than a log line further in.
            result.failed().forEach((sourceId, failure) -> LOG.warn(
                    "source {} failed to reconcile for {} {}: {}",
                    sourceId, definition.appId(), definition.version(), failure.toString()));
        }
    }

    /** Build the desired {@link SourceDefinition}s for this host's group from the definition JSON. */
    private List<SourceDefinition> parseSources(final AppDefinition definition) {
        final JsonNode root = read(definition.json());
        // The in-group source ids FIRST, so tablesBySource resolves ${ENV} only for tables this
        // process will actually run. Resolving every table's options here would warn about an unset
        // variable for a source belonging to another adapter group — a variable that is not this
        // process's business and that nobody in this deployment can act on. That is "naming the wrong
        // cause", which is the exact defect the warning was added to remove.
        final Set<String> inGroup = new LinkedHashSet<>();
        for (final JsonNode dataSource : root.path("dataSources")) {
            if (adapterGroup.equals(dataSource.path("adapterGroup").asText(""))) {
                inGroup.add(dataSource.path("id").asText(""));
            }
        }
        final Map<String, List<TableSpec>> tablesBySource = tablesBySource(root, inGroup);
        final List<SourceDefinition> sources = new ArrayList<>();
        for (final JsonNode dataSource : root.path("dataSources")) {
            final String id = dataSource.path("id").asText("");
            final String plugin = dataSource.path("plugin").asText("");
            final String group = dataSource.path("adapterGroup").asText("");
            if (!adapterGroup.equals(group)) {
                warnIfMeantForThisHost(id, plugin, group);
                continue;   // a source for another adapter group (or none) — not this host's to run
            }
            if (id.isEmpty() || plugin.isEmpty()) {
                continue;
            }
            sources.add(new SourceDefinition(id, plugin, config(dataSource.path("config"), id),
                    tablesBySource.getOrDefault(id, List.of()), throttle(dataSource.path("inboundThrottle"))));
        }
        return sources;
    }

    /**
     * Warn about an out-of-group source whose plugin IS registered on this host (#327).
     *
     * <p>Such a source publishes, never starts and serves no tables, with nothing in the log — and
     * because this host has its plugin, it is far more likely a missing or misspelt
     * {@code adapterGroup} than a source for another host. The plugin check is what keeps this from
     * naming the wrong cause: a source whose plugin is absent here (the monolith's {@code tree}
     * placeholder, or a two-tier source whose jar only the adapter tier ships) is not this host's
     * business, and stays silent, exactly as the {@code ${ENV}} warning does for the same reason.
     * Runs once per activation, from {@link #onActivated} only.
     *
     * <p>Only the group is escaped: publish validation restricts {@code id} to the metadata id pattern,
     * and {@code plugin} is printed only once it equals a registered plugin id, but nothing validates
     * {@code adapterGroup}'s spelling, so it could carry CR/LF into the log.
     */
    private void warnIfMeantForThisHost(final String id, final String plugin, final String group) {
        if (id.isEmpty() || plugin.isEmpty() || !host.hasPlugin(plugin)) {
            return;
        }
        LOG.warn("dataSource {} uses plugin {}, which this host has, but its adapterGroup is {} and this "
                + "host runs only group '{}': it will not start and serves no tables. Set "
                + "\"adapterGroup\": \"{}\" if this host should run it",
                id, plugin, group.isEmpty() ? "none" : "'" + UntrustedText.forLog(group, UntrustedText.LOG_LIMIT) + "'",
                adapterGroup, adapterGroup);
    }

    /** Source tables ({@code type == source}) grouped by their bound {@code source} id → key-only specs. */
    private Map<String, List<TableSpec>> tablesBySource(final JsonNode root,
            final Set<String> inGroupSources) {
        final Map<String, List<TableSpec>> bySource = new LinkedHashMap<>();
        for (final JsonNode table : root.path("tables")) {
            if (!"source".equals(table.path("type").asText())) {
                continue;
            }
            final String source = table.path("source").asText("");
            final String id = table.path("id").asText("");
            final List<String> key = new ArrayList<>();
            table.path("key").forEach(node -> key.add(node.asText()));
            if (source.isEmpty() || id.isEmpty() || key.isEmpty()
                    || !inGroupSources.contains(source)) {
                continue;
            }
            // The table's declared params (ADR-0035) travel with the spec, and without this line
            // nothing else carries them: the plugin host's refusal would never fire and a scoped
            // source would never learn its scope — the SPI able to express a thing that never
            // reaches it.
            final List<TableSpec.Param> params = new ArrayList<>();
            table.path("params").forEach(node -> {
                final String paramId = node.path("id").asText("");
                if (!paramId.isEmpty()) {
                    // The COLUMN, not just the id: metadata lets them differ, and dropping the
                    // column here made the adapter look for a field no row carries.
                    params.add(new TableSpec.Param(paramId,
                            node.path("column").asText(paramId), provenance(node)));
                }
            });
            // The table's sourceOptions (#217), which is what lets a metadata-bound Kafka or SQL table
            // name its topic or its query at all: both plugins read this map and refuse without it, and
            // this argument was Map.of() — so the SPI field existed, the plugins read it, and
            // plugin-spi.md documented it as coming from metadata while nothing populated it.
            final Map<String, String> options = new LinkedHashMap<>();
            DeclaredSourceOptions.of(table).forEach((name, value) ->
                    options.put(name, resolveEnv(value, id + "/sourceOptions/" + name)));
            bySource.computeIfAbsent(source, s -> new ArrayList<>())
                    .add(new TableSpec(id, key, TableSpec.of(id, key).schema(), Map.copyOf(options),
                            params, feedOf(table)));
        }
        return bySource;
    }

    /**
     * A table's declared feed (ADR-0035 §4): how its rows arrive, and how often to ask again.
     *
     * <p>Defaults to pushed, which is every table that predates this — and the default matters more
     * than the parse: a document that says nothing must keep behaving exactly as it did, or a slice
     * that adds a mode quietly changes every table that never asked for one.
     *
     * <p>The READING of it is {@link DeclaredFeed}, shared with the UI-server side, which asks the
     * same document the same question to decide whether a scope of this table can report a
     * truncation at all (slice 5c-ii). This used to be an inline copy, and two spellings of "what
     * makes a table pull" disagreeing would classify a truncating table as ignorable and report it
     * whole. Only the SPI translation stays here, because {@code TableSpec} is an adapter-side type.
     */
    private static TableSpec.Feed feedOf(final JsonNode table) {
        final DeclaredFeed declared = DeclaredFeed.of(table);
        return declared.isPull()
                ? TableSpec.Feed.polled(Duration.ofMillis(declared.refreshMs()))
                : TableSpec.Feed.pushed();
    }

    /**
     * A param's declared provenance, defaulting to the untrusted one.
     *
     * <p>{@code client} is the default because it is the WEAKEST claim: a document that says nothing
     * gets the provenance that grants nothing, so a param the plugin treats as entitlement-bearing is
     * refused at start rather than quietly accepted. Publish validation has already restricted the
     * spelling to these three (ADR-0035 §6), so an unrecognised one here means the two ends have
     * drifted — which is why it falls to CLIENT rather than guessing.
     */
    private static TableSpec.Provenance provenance(final JsonNode param) {
        return switch (param.path("provenance").asText("client")) {
            case "principal" -> TableSpec.Provenance.PRINCIPAL;
            case "literal" -> TableSpec.Provenance.LITERAL;
            default -> TableSpec.Provenance.CLIENT;
        };
    }

    /** Stringify a config object's values (numbers/booleans → text), resolving {@code ${ENV}} placeholders. */
    private Map<String, String> config(final JsonNode configNode, final String sourceId) {
        final Map<String, String> config = new LinkedHashMap<>();
        configNode.fieldNames().forEachRemaining(name ->
                config.put(name, resolveEnv(configNode.path(name).asText(""),
                        sourceId + "/config/" + name)));
        return config;
    }

    /** An inbound throttle from {@code inboundThrottle}, or unlimited when absent/zero (matches metadata). */
    private static ThrottleConfig throttle(final JsonNode throttleNode) {
        final int perKey = throttleNode.path("maxUpdatesPerSecPerKey").asInt(0);
        if (perKey <= 0) {
            return ThrottleConfig.unlimited();
        }
        return ThrottleConfig.perKey(perKey, throttleNode.path("coalesce").asBoolean(true));
    }

    /**
     * Resolve {@code ${NAME}} placeholders, WARNING when the variable is unset.
     *
     * <p>The warning is the point. An unset variable resolves to empty, so {@code "${VENUE_ID}"} yields
     * {@code ""} and the plugin then reports "table 't' has no sourceOptions[topic]" — naming the wrong
     * cause — while {@code "venue-${VENUE_ID}"} yields {@code "venue-"}, which is equally wrong and not
     * empty at all. So the trigger is the UNRESOLVED PLACEHOLDER, not an empty result: it catches both,
     * and it always has a name to print.
     *
     * <p>A warning rather than a throw, and the reason is structural: {@code onActivated} catches
     * {@code RuntimeException} from {@code parseSources} and leaves the running sources untouched, so
     * throwing here would be fail-SILENT — the operator would see one line about a parse failure and the
     * old sources still running.
     *
     * <p>Applied to {@code dataSources[].config} as well as to {@code sourceOptions}. Both are resolved
     * by this one helper, and {@code config} has the identical defect today — an unset
     * {@code ${KAFKA_MD_BOOTSTRAP}} yields a present-but-empty {@code bootstrapServers}, so the source
     * starts against nothing instead of refusing.
     *
     * @param where table/source and key, for the warning — this helper cannot see either otherwise
     */
    private String resolveEnv(final String value, final String where) {
        final Matcher matcher = ENV_PLACEHOLDER.matcher(value);
        final StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            final String name = matcher.group(1);
            final String found = env.apply(name);
            if (found == null) {
                LOG.warn("{}: ${{}} is not set in the server environment; it resolves to empty, which "
                        + "the plugin will report as a missing option rather than an unset variable",
                        where, name);
            }
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(found == null ? "" : found));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }

    private JsonNode read(final String json) {
        try {
            return mapper.readTree(json);
        } catch (final com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("invalid metadata json", e);
        }
    }
}
