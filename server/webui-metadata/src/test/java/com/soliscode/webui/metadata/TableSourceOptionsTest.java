/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Publish rules for a source table's {@code sourceOptions} (#217), and the reconcile-side reader.
 *
 * <p>The field exists because two plugins already read it and already refuse without it —
 * {@code KafkaConsumerPlugin} wants {@code topic}, {@code SqlPlugin} wants {@code query} — while the only
 * producer passed an empty map. The interesting rule is the one that is STRICTER than its neighbour:
 * values must be JSON strings, where {@code dataSources[].config} silently coerces.
 */
final class TableSourceOptionsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MetadataValidator validator = new MetadataValidator();

    /**
     * A document at {@code version} whose {@code book} table carries {@code options}.
     *
     * <p>A virtual table needs a {@code pipeline} rather than a {@code source}/{@code columns} pair, so
     * the two kinds are built separately — a shared skeleton produced a document that failed on the
     * missing pipeline before ever reaching the rule under test, which is a fixture that cannot see what
     * it was written for.
     */
    private static String doc(final String version, final String type, final String options) {
        final String table = "virtual".equals(type)
                ? """
                  { "id": "book", "type": "virtual", "key": [ "sym" ],
                    "pipeline": [ { "op": "filter", "input": "src", "expr": "sym != ''" } ],
                    "sourceOptions": %s }""".formatted(options)
                : """
                  { "id": "book", "type": "source", "source": "md", "key": [ "sym" ],
                    "columns": [ { "id": "sym", "type": "string" } ],
                    "sourceOptions": %s }""".formatted(options);
        return """
                {
                  "metadataVersion": "%s",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "md", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [
                    { "id": "src", "type": "source", "source": "md", "key": [ "sym" ],
                      "columns": [ { "id": "sym", "type": "string" } ] },
                  %s ]
                }
                """.formatted(version, table);
    }

    private void accepts(final String json) {
        final List<MetadataError> errors = validator.validate(json);
        assertTrue(errors.isEmpty(), "expected a clean publish but got: " + errors);
    }

    private void rejects(final String json, final String fragment) {
        final List<MetadataError> errors = validator.validate(json);
        assertTrue(errors.stream().anyMatch(e -> e.message().contains(fragment)),
                "expected an error containing '" + fragment + "' but got: " + errors);
    }

    @Test
    void acceptsStringValuesOnASourceTable() {
        accepts(doc("1.18", "source", "{ \"topic\": \"market.book\", \"format\": \"json\" }"));
    }

    @Test
    void acceptsAnEmptyObject() {
        accepts(doc("1.18", "source", "{}"));
    }

    /**
     * A number is REJECTED, not coerced — and this is the assertion that makes the rule a rule.
     *
     * <p>{@code asText()} would have turned {@code 500} into {@code "500"} silently, which is exactly
     * what {@code dataSources[].config} does two lines up in the same document. A plugin reads these by
     * key, so a coerced value is a configuration error that surfaces much later as a plugin failure.
     */
    @Test
    void rejectsANonStringValue() {
        rejects(doc("1.18", "source", "{ \"maxPollRecords\": 500 }"), "must be a string");
        rejects(doc("1.18", "source", "{ \"nested\": { \"a\": \"b\" } }"), "must be a string");
        rejects(doc("1.18", "source", "{ \"list\": [ \"a\" ] }"), "must be a string");
    }

    /** A JSON null is an error, not "absent" — {@code Map.copyOf} would NPE on it anyway. */
    @Test
    void rejectsANullValue() {
        rejects(doc("1.18", "source", "{ \"topic\": null }"), "must be a string");
    }

    /** A blank key is unreachable: a plugin asks by name and could never ask for "". */
    @Test
    void rejectsABlankKey() {
        rejects(doc("1.18", "source", "{ \"\": \"x\" }"), "must not be blank");
    }

    /**
     * A virtual table has no plugin to read options, so the field is REFUSED rather than ignored.
     *
     * <p>The precedent is two methods away in the validator: {@code params} was read for a source table
     * and silently ignored on a virtual one, which shipped a table that published clean and served
     * nothing.
     */
    @Test
    void rejectsSourceOptionsOnAVirtualTable() {
        rejects(doc("1.18", "virtual", "{ \"topic\": \"t\" }"), "only valid on a source table");
    }

    /**
     * A non-object is rejected — and this is the check that matters most.
     *
     * <p>Without it the reader returns an empty map for a non-object, so the document publishes clean and
     * the plugin then reports "no sourceOptions[topic]": the "publishes clean, serves nothing" failure
     * this class exists to prevent, with the author's own array sitting in the document looking correct.
     */
    @Test
    void rejectsANonObject() {
        rejects(doc("1.18", "source", "[ ]"), "must be an object");
        rejects(doc("1.18", "source", "\"topic=x\""), "must be an object");
    }

    /** A JSON null for the whole field is "absent", which is the one reading that costs nothing. */
    @Test
    void acceptsAnExplicitNullAsAbsent() {
        accepts(doc("1.18", "source", "null"));
    }

    /**
     * A blank VALUE is rejected, the symmetric twin of the blank-key rule.
     *
     * <p>Both bundled readers test {@code isBlank}, so a blank option is a MISSING option to them — the
     * table publishes, reconciles, starts healthy and fails on the first subscribe. Statically
     * detectable, unlike the {@code ${ENV}} case that only the reconcile-time warning can catch.
     */
    @Test
    void rejectsABlankValue() {
        rejects(doc("1.18", "source", "{ \"topic\": \"\" }"), "must not be blank");
        rejects(doc("1.18", "source", "{ \"topic\": \"   \" }"), "must not be blank");
    }

    @Test
    void isFencedAtMetadataVersion118() {
        rejects(doc("1.17", "source", "{ \"topic\": \"t\" }"), "requires metadataVersion 1.18");
    }

    /**
     * The fence comes FIRST, so a pre-1.18 author gets one error about the version rather than a second
     * about placement — the version is the thing they have to change.
     */
    @Test
    void thePreVersionErrorIsAboutTheVersionNotThePlacement() {
        final List<MetadataError> errors = validator.validate(doc("1.17", "virtual", "{ \"t\": \"x\" }"));
        assertTrue(errors.stream().anyMatch(e -> e.message().contains("requires metadataVersion")),
                "the version error is present: " + errors);
        assertTrue(errors.stream().noneMatch(e -> e.message().contains("only valid on a source table")),
                "and the placement error is not, so the author fixes one thing: " + errors);
    }

    /**
     * 1.9 vs 1.10 — the pair a lexical comparison gets backwards.
     *
     * <p>Not a hypothetical: {@code "1.10".compareTo("1.9")} is negative, so a lexical fence decides 1.10
     * predates 1.9 and every rule fenced after 1.9 silently stops fencing. {@code MetadataVersions} exists
     * for this, and exercising the pair is what proves this rule went through it.
     */
    @Test
    void theFenceSurvivesTheLexicalTrap() {
        rejects(doc("1.9", "source", "{ \"topic\": \"t\" }"), "requires metadataVersion 1.18");
        rejects(doc("1.10", "source", "{ \"topic\": \"t\" }"), "requires metadataVersion 1.18");
    }

    /** The reconcile-side reader is ungated and does not re-validate — publish decides, reconcile reads. */
    @Test
    void theReaderReturnsTheDeclaredOptions() throws Exception {
        final var table = MAPPER.readTree("""
                { "id": "book", "sourceOptions": { "topic": "t1", "format": "json" } }""");
        assertEquals(Map.of("topic", "t1", "format", "json"), DeclaredSourceOptions.of(table));
    }

    @Test
    void theReaderReturnsEmptyWhenAbsent() throws Exception {
        assertEquals(Map.of(), DeclaredSourceOptions.of(MAPPER.readTree("{ \"id\": \"book\" }")));
    }
}
