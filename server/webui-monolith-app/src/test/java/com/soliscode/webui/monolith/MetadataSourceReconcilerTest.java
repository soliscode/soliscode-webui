/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.datasource.filesystem.FilesystemPlugin;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.system.SystemInfoPlugin;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataValidator;
import com.soliscode.webui.plugin.host.PluginHost;
import com.soliscode.webui.plugin.host.ReconcileResult;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.SourceHandle;
import com.soliscode.webui.plugin.host.SourceStatus;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The metadata → source reconciliation bridge (ADR-0021 / O7): parse dataSources for the group. */
class MetadataSourceReconcilerTest {

    private static final String JSON = """
            {"app":{"id":"a","version":"1"},
             "dataSources":[
               {"id":"src.static","plugin":"soliscode.other"},
               {"id":"prices-sim","plugin":"soliscode.market-simulator","adapterGroup":"monolith",
                "config":{"instrumentCount":"10000","updatesPerTick":"100"},
                "inboundThrottle":{"maxUpdatesPerSecPerKey":10,"coalesce":true}}],
             "tables":[
               {"id":"prices","type":"source","source":"prices-sim","key":["symbol"],
                "columns":[{"id":"symbol","type":"string"}]},
               {"id":"blotter","type":"source","source":"prices-sim","key":["id"],
                "columns":[{"id":"id","type":"string"}]},
               {"id":"tree","type":"source","source":"src.static","key":["id"],
                "columns":[{"id":"id","type":"string"}]}]}""";

    private static final String OPTIONS_JSON = """
            {"metadataVersion":"1.18","app":{"id":"a","version":"1","title":"A"},
             "dataSources":[{"id":"md","plugin":"soliscode.kafka-consumer","adapterGroup":"monolith",
                             "config":{"bootstrapServers":"localhost:9092"}}],
             "tables":[{"id":"book","type":"source","source":"md","key":["sym"],
                        "sourceOptions":{"topic":"market.${VENUE_ID}.state.book","format":"json"},
                        "columns":[{"id":"sym","type":"string"}]}]}""";

    private static final String MISGROUPED_JSON = """
            {"app":{"id":"a","version":"1"},
             "dataSources":[
               {"id":"no-group","plugin":"soliscode.filesystem"},
               {"id":"wrong-group","plugin":"soliscode.system","adapterGroup":"monolit"},
               {"id":"elsewhere","plugin":"soliscode.kafka-consumer","adapterGroup":"md-adapters"},
               {"id":"fine","plugin":"soliscode.system","adapterGroup":"monolith"}]}""";

    private static AppDefinition def(final String json) {
        return new AppDefinition("a", "1", "etag", json);
    }

    @Test
    void reconcilesOnlyThisGroupsSourcesWithConfigTablesAndThrottle() {
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "monolith").onActivated(def(JSON));

        assertNotNull(host.lastDesired, "reconcile was called");
        assertEquals(1, host.lastDesired.size(), "only the monolith-group source is managed");
        final SourceDefinition prices = host.lastDesired.get(0);
        assertEquals("prices-sim", prices.sourceId());
        assertEquals("soliscode.market-simulator", prices.pluginId());
        assertEquals("10000", prices.config().get("instrumentCount"));
        assertEquals("100", prices.config().get("updatesPerTick"));
        // Its tables are the source-tables bound to it — prices + blotter, NOT the out-of-group tree.
        assertEquals(Set.of("prices", "blotter"),
                prices.tables().stream().map(TableSpec::tableId).collect(Collectors.toSet()));
        assertEquals(10, prices.throttle().maxUpdatesPerSecPerKey());
    }

    /**
     * The point of #217: a table's {@code sourceOptions} reach the plugin, with {@code ${ENV}} resolved.
     *
     * <p>Asserted on the {@link TableSpec} the HOST receives, not on the validator accepting the
     * document — those are different claims, and only this one is what
     * {@code KafkaConsumerPlugin.requireTopic} actually reads.
     */
    @Test
    void sourceOptionsReachThePluginWithEnvResolved() {
        // The fixture must be PUBLISHABLE, or "publish accepts sourceOptions" and "the reconciler
        // delivers sourceOptions" are proven over two different documents with nothing pinning that one
        // document does both. The first version of this had no `app.version` and could never have
        // reached onActivated -- the guard idiom for exactly this is 120 lines below.
        assertTrue(new MetadataValidator().validate(OPTIONS_JSON).isEmpty(),
                "the fixture must be a document publish accepts: "
                        + new MetadataValidator().validate(OPTIONS_JSON));

        final CapturingHost host = new CapturingHost();
        // Answers for VENUE_ID and nothing else. A stub returning a value for every OTHER name passes
        // even if the code looks up `${VENUE_ID}` rather than `VENUE_ID` -- group(0) vs group(1).
        new MetadataSourceReconciler(host, "monolith",
                name -> "VENUE_ID".equals(name) ? "XLON" : null).onActivated(def(OPTIONS_JSON));

        final TableSpec book = host.lastDesired.get(0).tables().get(0);
        assertEquals("market.XLON.state.book", book.sourceOptions().get("topic"),
                "the plugin sees the resolved topic; before #217 this map was always empty");
        assertEquals("json", book.sourceOptions().get("format"), "a literal value survives untouched");
    }

    /**
     * An unset variable resolves to EMPTY, which is why the reconciler warns.
     *
     * <p>Without the warning the operator sees {@code "table 'book' has no sourceOptions[topic]"} from the
     * plugin — naming the wrong cause — or, for {@code "venue-${UNSET}"}, a silently wrong non-empty
     * value. The trigger is the unresolved placeholder rather than an empty result, because the second
     * case is not empty at all.
     */
    @Test
    void anUnsetPlaceholderResolvesToEmptyRatherThanTheLiteral() {
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "monolith", name -> null).onActivated(def(OPTIONS_JSON));

        final TableSpec book = host.lastDesired.get(0).tables().get(0);
        assertEquals("market..state.book", book.sourceOptions().get("topic"),
                "unset resolves to empty, so the placeholder does not survive into the topic name");
    }

    /**
     * ...AND IT IS WARNED ABOUT, which is the whole reason the lookup is a constructor seam.
     *
     * <p>The first version of these tests asserted only the resolved value — already the behaviour
     * before this change — so deleting the warning entirely left the suite green. The idiom is 120
     * lines below, and its own javadoc reads: "that is a reason to add fifteen lines, not a reason to
     * assert less than the property." I wrote that sentence, then did the opposite here.
     */
    @Test
    void anUnsetPlaceholderIsWarnedAboutNamingTheTableTheKeyAndTheVariable() {
        final CapturingHost host = new CapturingHost();
        final Logger logger = (Logger) LoggerFactory.getLogger(MetadataSourceReconciler.class);
        final ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        try {
            new MetadataSourceReconciler(host, "monolith", name -> null).onActivated(def(OPTIONS_JSON));
        } finally {
            logger.detachAppender(captured);
        }

        final String warned = captured.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining(" | "));
        assertTrue(warned.contains("book/sourceOptions/topic"),
                "the warning names the table and the key: " + warned);
        assertTrue(warned.contains("VENUE_ID"), "...and the variable: " + warned);
    }

    /**
     * The trigger is the unresolved PLACEHOLDER, not an empty result — claimed in prose until now.
     *
     * <p>{@code "venue-${VENUE_ID}"} unset resolves to {@code "venue-"}: not empty, equally wrong, and a
     * rule keyed on emptiness would have said nothing about it at all.
     */
    @Test
    void aPartiallyResolvedValueIsStillWarnedAbout() {
        final String json = OPTIONS_JSON.replace("market.${VENUE_ID}.state.book", "venue-${VENUE_ID}");
        final Logger logger = (Logger) LoggerFactory.getLogger(MetadataSourceReconciler.class);
        final ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        final CapturingHost host = new CapturingHost();
        try {
            new MetadataSourceReconciler(host, "monolith", name -> null).onActivated(def(json));
        } finally {
            logger.detachAppender(captured);
        }

        assertEquals("venue-", host.lastDesired.get(0).tables().get(0).sourceOptions().get("topic"),
                "non-empty, and wrong");
        assertTrue(captured.list.stream()
                        .filter(event -> event.getLevel() == Level.WARN)
                        .anyMatch(event -> event.getFormattedMessage().contains("VENUE_ID")),
                "an emptiness-keyed rule would have said nothing here");
    }

    /**
     * A table's declared params travel with its {@link TableSpec} (ADR-0035).
     *
     * <p>Nothing else carries them. Without this the plugin host's refusal could never fire and a
     * scoped source would never learn its scope — the SPI able to express a thing that never reaches
     * it, which is the shape of gap that reads as "implemented" right up until someone uses it.
     */
    @Test
    void aTablesDeclaredParamsTravelWithItsSpec() {
        final String json = """
                {"app":{"id":"a","version":"1"},
                 "dataSources":[
                   {"id":"fs","plugin":"soliscode.fs","adapterGroup":"monolith"}],
                 "tables":[
                   {"id":"files","type":"source","source":"fs","key":["dir","path"],
                    "columns":[{"id":"dir","type":"string"},{"id":"path","type":"string"}],
                    "params":[{"id":"dir","type":"string"},
                              {"id":"path","type":"string","provenance":"principal"}]},
                   {"id":"plain","type":"source","source":"fs","key":["id"],
                    "columns":[{"id":"id","type":"string"}]}]}""";
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "monolith").onActivated(def(json));

        final SourceDefinition source = host.lastDesired.get(0);
        final TableSpec files = source.tables().stream()
                .filter(t -> "files".equals(t.tableId())).findFirst().orElseThrow();
        // Provenance travels too, and its DEFAULT is the untrusted one: a document that says nothing
        // gets the claim that grants nothing, so an entitlement-bearing param is refused at start
        // rather than quietly accepted (ADR-0035 §6).
        assertEquals(List.of(new TableSpec.Param("dir", TableSpec.Provenance.CLIENT),
                        new TableSpec.Param("path", TableSpec.Provenance.PRINCIPAL)),
                files.params());
        // ...and a table that declares none still carries none, which is every existing table.
        final TableSpec plain = source.tables().stream()
                .filter(t -> "plain".equals(t.tableId())).findFirst().orElseThrow();
        assertTrue(plain.params().isEmpty(), "an unscoped table stays unscoped");
    }

    /**
     * The provenance vocabulary is written down TWICE — as strings the metadata validator accepts and
     * as {@link TableSpec.Provenance} constants the host enforces on — with this reconciler mapping
     * between them. Two statements of one rule drift, so the enum is made the authority and every
     * constant is required to survive the whole round trip.
     *
     * <p>What this catches: a constant added to the enum that publish rejects, a renamed spelling, and
     * a mapping that quietly falls through to CLIENT. It deliberately does not claim the reverse — a
     * spelling the validator accepts with no constant behind it — because the enum cannot enumerate
     * what it does not have; that direction is held by the validator's own reject test.
     */
    @Test
    void everyProvenanceTheEnumDefinesSurvivesPublishAndMapsBack() {
        for (final TableSpec.Provenance provenance : TableSpec.Provenance.values()) {
            final String spelling = provenance.name().toLowerCase(Locale.ROOT);
            final String json = """
                    {"metadataVersion":"1.14","app":{"id":"a","version":"1"},
                     "dataSources":[{"id":"fs","plugin":"soliscode.fs","adapterGroup":"monolith"}],
                     "tables":[
                       {"id":"files","type":"source","source":"fs","key":["dir"],
                        "columns":[{"id":"dir","type":"string"}],
                        "params":[{"id":"dir","type":"string","provenance":"%s"}]}]}"""
                    .formatted(spelling);

            assertTrue(new MetadataValidator().validate(json).isEmpty(),
                    "publish rejects the spelling of " + provenance + ": "
                            + new MetadataValidator().validate(json));

            final CapturingHost host = new CapturingHost();
            new MetadataSourceReconciler(host, "monolith").onActivated(def(json));
            final TableSpec files = host.lastDesired.get(0).tables().get(0);
            assertEquals(provenance, files.params().get(0).provenance(),
                    "'" + spelling + "' must map back to " + provenance);
        }
    }

    @Test
    void anotherGroupReconcilesNothing() {
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "md-adapters").onActivated(def(JSON));
        assertTrue(host.lastDesired.isEmpty(), "no dataSource is in the md-adapters group");
    }

    @Test
    void invalidJsonLeavesSourcesUntouched() {
        final CapturingHost host = new CapturingHost();
        new MetadataSourceReconciler(host, "monolith").onActivated(def("{ not json"));
        assertNull(host.lastDesired, "a parse failure does not reconcile (sources left as-is)");
    }

    /**
     * A per-source reconcile failure reaches the log WITH ITS MESSAGE, not as a bare source id.
     *
     * <p>The refusals this class reports are the entire value of a start-time guard, and before this the
     * branch logged {@code result.failed().keySet()} — so a diagnostic that named the plugin, the param,
     * the table and the fix arrived as one id. A map nobody reads is the same as no diagnostic.
     *
     * <p><strong>This asserts the rendered text, and the first version of it did not.</strong> That one
     * merely made the branch execute, and reverting the fix left it green — a test that could not fail,
     * pinning the sentence this change's own claim rests on. There was no log-capture idiom in the server
     * tests to copy; that is a reason to add fifteen lines, not a reason to assert less than the property.
     */
    @Test
    void aPerSourceReconcileFailureIsLoggedWithItsMessageNotJustItsId() {
        final CapturingHost host = new CapturingHost();
        host.nextFailures = Map.of("fs",
                new IllegalArgumentException("transport does not carry scopes"));
        final Logger logger = (Logger) LoggerFactory.getLogger(MetadataSourceReconciler.class);
        final ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        try {
            new MetadataSourceReconciler(host, "monolith").onActivated(def(JSON));
        } finally {
            logger.detachAppender(captured);
        }

        final String warned = captured.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining(" | "));
        assertTrue(warned.contains("transport does not carry scopes"),
                "the failure's own message must reach the log: " + warned);
        assertTrue(warned.contains("fs"), "...and say which source it was about: " + warned);
    }

    /** The WARN lines one activation of {@code json} logs, joined. */
    private static String warningsFor(final CapturingHost host, final String group, final String json) {
        final Logger logger = (Logger) LoggerFactory.getLogger(MetadataSourceReconciler.class);
        final ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        try {
            new MetadataSourceReconciler(host, group, name -> "set").onActivated(def(json));
        } finally {
            logger.detachAppender(captured);
        }
        return captured.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining(" | "));
    }

    /**
     * #327: an out-of-group source whose plugin this host HAS is warned about, naming the source, the
     * plugin, its group (or "none") and this host's group — and one whose plugin is absent is not.
     */
    @Test
    void anOutOfGroupSourceWhosePluginIsHereIsWarnedAboutAndOnlyThat() {
        final CapturingHost host = new CapturingHost();
        host.plugins = Set.of("soliscode.filesystem", "soliscode.system");
        final String warned = warningsFor(host, "monolith", MISGROUPED_JSON);

        assertTrue(warned.contains("dataSource no-group uses plugin soliscode.filesystem")
                && warned.contains("its adapterGroup is none and this host runs only group 'monolith'"),
                "a missing group is named as none: " + warned);
        assertTrue(warned.contains("dataSource wrong-group uses plugin soliscode.system")
                && warned.contains("its adapterGroup is 'monolit'"),
                "a misspelt group is named as written: " + warned);
        assertFalse(warned.contains("elsewhere"),
                "a source whose plugin is not on this host is another host's business: " + warned);
        assertFalse(warned.contains("fine"), "an in-group source is not warned about: " + warned);
        // Once per activation: exactly the two misgrouped sources whose plugin is here, one line each.
        assertEquals(2, warned.split(" \\| ").length, "one warning per such source: " + warned);
        assertEquals(List.of("fine"),
                host.lastDesired.stream().map(SourceDefinition::sourceId).toList(),
                "the warning changes nothing about what is reconciled");
    }

    /** The publisher-chosen group cannot forge a log line: CR/LF in it is escaped (#264 idiom). */
    @Test
    void aGroupWithALineBreakCannotForgeALogLine() {
        final CapturingHost host = new CapturingHost();
        host.plugins = Set.of("soliscode.system");
        final String warned = warningsFor(host, "monolith", """
                {"app":{"id":"a","version":"1"},
                 "dataSources":[{"id":"s","plugin":"soliscode.system",
                                 "adapterGroup":"x\\nWARN forged line"}]}""");
        assertTrue(warned.contains("dataSource s uses plugin soliscode.system"), warned);
        assertFalse(warned.contains("\n"), "no raw line break reaches the log: " + warned);
    }

    /**
     * The bundled documents must activate without this warning: each one's out-of-group placeholder
     * ({@code src.simulator}) names a plugin the monolith does not register. Checked against the ids the
     * monolith actually bundles, so renaming a plugin onto a placeholder's id turns this red.
     */
    @Test
    void theBundledDocumentsRaiseNoMisgroupedWarning() throws Exception {
        final CapturingHost host = new CapturingHost();
        host.plugins = Set.of(new MarketSimulatorPlugin().descriptor().pluginId(),
                new SystemInfoPlugin().descriptor().pluginId(),
                new FilesystemPlugin().descriptor().pluginId());
        for (final String name : List.of("demo.json", "demo-system.json", "dev-harness.json")) {
            try (InputStream in = getClass().getResourceAsStream("/metadata/" + name)) {
                assertNotNull(in, name);
                final String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                final String warned = warningsFor(host, "monolith", json);
                assertFalse(warned.contains("which this host has"), name + ": " + warned);
                assertFalse(host.lastDesired.isEmpty(), name + " reconciles at least one source");
            }
        }
    }

    /** A PluginHost that only records the desired set passed to reconcile. */
    private static final class CapturingHost implements PluginHost {

        private List<SourceDefinition> lastDesired;
        /** Set to make the next reconcile report a per-source failure, so that branch executes. */
        private Map<String, Throwable> nextFailures = Map.of();
        /** The plugin ids this host claims to have registered (#327). */
        private Set<String> plugins = Set.of();

        @Override
        public boolean hasPlugin(final String pluginId) {
            return plugins.contains(pluginId);
        }

        @Override
        public void loadPlugins(final Path pluginDir) {
        }

        @Override
        public SourceHandle startSource(final SourceDefinition definition) {
            return null;
        }

        @Override
        public void stopSource(final String sourceId) {
        }

        @Override
        public ReconcileResult reconcile(final Collection<SourceDefinition> desired) {
            this.lastDesired = new ArrayList<>(desired);
            return new ReconcileResult(Set.of(), Set.of(), Set.of(), Set.of(), nextFailures);
        }

        @Override
        public Collection<SourceStatus> status() {
            return List.of();
        }
    }
}
