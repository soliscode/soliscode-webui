package com.soliscode.webui.monolith;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.plugin.host.PluginHost;
import com.soliscode.webui.plugin.host.ReconcileResult;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.ThrottleConfig;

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

    private static final Logger log = LoggerFactory.getLogger(MetadataSourceReconciler.class);
    private static final Pattern ENV_PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

    private final PluginHost host;
    private final String adapterGroup;
    private final ObjectMapper mapper = new ObjectMapper();

    MetadataSourceReconciler(final PluginHost pluginHost, final String group) {
        this.host = pluginHost;
        this.adapterGroup = group;
    }

    @Override
    public void onActivated(final AppDefinition definition) {
        final List<SourceDefinition> desired;
        try {
            desired = parseSources(definition);
        } catch (final RuntimeException e) {
            // The definition already passed publish validation, so this is unexpected; leave sources as-is
            // rather than reconciling to a partial/empty set that would stop a running source.
            log.warn("could not parse data sources for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
            return;
        }
        final ReconcileResult result = host.reconcile(desired);
        log.info("reconciled sources for {} {} (group={}): started={} stopped={} patched={} restarted={}",
                definition.appId(), definition.version(), adapterGroup, result.started(), result.stopped(),
                result.patched(), result.restarted());
        if (!result.allSucceeded()) {
            // The MESSAGES, not the ids. `ReconcileResult.failed()` is a map to Throwables and nothing
            // read them, so a refusal that went to some trouble to say WHY — which plugin, which
            // param, which table, what to change — arrived as a source id and nothing else. A
            // diagnostic thrown into a value with no reader is the same as no diagnostic, and it is
            // the whole reason a start-time refusal is worth more than a log line further in.
            result.failed().forEach((sourceId, failure) -> log.warn(
                    "source {} failed to reconcile for {} {}: {}",
                    sourceId, definition.appId(), definition.version(), failure.toString()));
        }
    }

    /** Build the desired {@link SourceDefinition}s for this host's group from the definition JSON. */
    private List<SourceDefinition> parseSources(final AppDefinition definition) {
        final JsonNode root = read(definition.json());
        final Map<String, List<TableSpec>> tablesBySource = tablesBySource(root);
        final List<SourceDefinition> sources = new ArrayList<>();
        for (final JsonNode dataSource : root.path("dataSources")) {
            if (!adapterGroup.equals(dataSource.path("adapterGroup").asText(""))) {
                continue;   // a source for another adapter group (or none) — not this host's to run
            }
            final String id = dataSource.path("id").asText("");
            final String plugin = dataSource.path("plugin").asText("");
            if (id.isEmpty() || plugin.isEmpty()) {
                continue;
            }
            sources.add(new SourceDefinition(id, plugin, config(dataSource.path("config")),
                    tablesBySource.getOrDefault(id, List.of()), throttle(dataSource.path("inboundThrottle"))));
        }
        return sources;
    }

    /** Source tables ({@code type == source}) grouped by their bound {@code source} id → key-only specs. */
    private static Map<String, List<TableSpec>> tablesBySource(final JsonNode root) {
        final Map<String, List<TableSpec>> bySource = new LinkedHashMap<>();
        for (final JsonNode table : root.path("tables")) {
            if (!"source".equals(table.path("type").asText())) {
                continue;
            }
            final String source = table.path("source").asText("");
            final String id = table.path("id").asText("");
            final List<String> key = new ArrayList<>();
            table.path("key").forEach(node -> key.add(node.asText()));
            if (source.isEmpty() || id.isEmpty() || key.isEmpty()) {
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
            bySource.computeIfAbsent(source, s -> new ArrayList<>())
                    .add(new TableSpec(id, key, TableSpec.of(id, key).schema(), Map.of(), params,
                            feedOf(table)));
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
    private static Map<String, String> config(final JsonNode configNode) {
        final Map<String, String> config = new LinkedHashMap<>();
        configNode.fieldNames().forEachRemaining(name ->
                config.put(name, resolveEnv(configNode.path(name).asText(""))));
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

    private static String resolveEnv(final String value) {
        final Matcher matcher = ENV_PLACEHOLDER.matcher(value);
        final StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            final String env = System.getenv(matcher.group(1));
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(env == null ? "" : env));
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
