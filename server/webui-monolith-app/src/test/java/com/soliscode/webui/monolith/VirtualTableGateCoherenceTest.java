/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataValidator;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A virtual table passes through TWO independent gates, in two modules: {@link MetadataValidator}
 * decides what may be PUBLISHED (webui-metadata) and {@link VirtualTableSpecParser} decides what can
 * be RECONCILED into a running catalog (here). Each was well tested on its own — and they disagreed
 * for the entire life of the {@code union} operator (#138), which the engine implements, the parser
 * accepts, doc 06 documents, and the publish allow-list omitted. Every union test lived on the
 * reconcile side, so nothing ever asked whether a pipeline that RECONCILES also PUBLISHES.
 *
 * <p>This is that question, asked of one document per operator. It is deliberately not a test of
 * either gate's rules — those belong with each gate — but of the claim the two of them make
 * together: that the set of pipelines the framework accepts is one set, not two.
 */
class VirtualTableGateCoherenceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** One document per pipeline operator doc 06 defines, each exercising it minimally. */
    static List<org.junit.jupiter.params.provider.Arguments> operators() {
        return List.of(
                org.junit.jupiter.params.provider.Arguments.of("filter",
                        """
                        { "op": "filter", "input": "eu", "expr": "px > 0.0" }"""),
                org.junit.jupiter.params.provider.Arguments.of("project",
                        """
                        { "op": "project", "input": "eu", "columns": ["id", "px"] }"""),
                org.junit.jupiter.params.provider.Arguments.of("derive",
                        """
                        { "op": "derive", "input": "eu",
                          "columns": [ {"id":"twice","type":"decimal","expr":"px * 2.0"} ] }"""),
                org.junit.jupiter.params.provider.Arguments.of("join",
                        """
                        { "op": "filter", "input": "eu", "expr": "true" },
                        { "op": "join", "right": "us", "on": {"id":"id"}, "select": {"other":"px"} }"""),
                org.junit.jupiter.params.provider.Arguments.of("aggregate",
                        """
                        { "op": "aggregate", "input": "eu", "groupBy": ["id"],
                          "aggregates": [ {"id":"total","fn":"sum","of":"px"} ] }"""),
                // The operator this test exists for: implemented, documented, reconcilable — and
                // unpublishable, because only one of the two gates had ever heard of it.
                org.junit.jupiter.params.provider.Arguments.of("union",
                        """
                        { "op": "union", "inputs": ["eu", "us"] }"""));
    }

    @ParameterizedTest(name = "a `{0}` pipeline both publishes and reconciles")
    @MethodSource("operators")
    void aPipelineThatReconcilesAlsoPublishes(final String operator, final String pipeline) {
        final String json = definition(pipeline);

        final List<MetadataError> errors = new MetadataValidator().validate(json);
        assertTrue(errors.isEmpty(),
                () -> "the '" + operator + "' operator does not PUBLISH: " + errors);

        final VirtualTableCatalog catalog = parse(json);
        assertNotNull(catalog.virtualTables().get("derived"),
                () -> "the '" + operator + "' operator does not RECONCILE");
    }

    /**
     * A mismatched-key union publishes and is then rejected at reconcile. Not because the validator
     * cannot see per-table keys — the declared `key[]` is right there — but because deciding a
     * union's alignment needs each input's RESOLVED output key, which exists only once the pipelines
     * are compiled in dependency order. Pinned so the asymmetry is a recorded decision rather than a
     * surprise: publish catches what a document can say, reconcile catches what it can mean.
     */
    @Test
    void aKeyMismatchedUnionPublishesButIsRejectedAtReconcile() {
        final String json = definition("""
                { "op": "union", "inputs": ["eu", "by-name"] }""");
        assertTrue(new MetadataValidator().validate(json).isEmpty(),
                "the document is structurally valid — alignment needs resolved output keys");
        assertTrue(
                org.junit.jupiter.api.Assertions
                        .assertThrows(IllegalArgumentException.class, () -> parse(json))
                        .getMessage().contains("does not match the head input"),
                "reconcile is where a union's key alignment is decided");
    }

    /**
     * A SCOPED virtual table is the newest way the two gates can disagree (ADR-0035 §5): `params` on
     * a virtual table was read by neither for its whole life, and `paramMap` is a member publish has
     * never seen. A pipeline that reconciles must still publish — including the view over it, which
     * is where the §7 obligation ("a required param needs a view param") lands.
     */
    @Test
    void aScopedVirtualTableBothPublishesAndReconciles() {
        final String json = """
            { "metadataVersion": "1.17",
              "app": { "id": "coherence-app", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p" } ],
              "contextTypes": [ { "type": "t" } ],
              "tables": [
                { "id": "files", "type": "source", "source": "s", "key": ["dir", "name"],
                  "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
                  "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                               {"id":"size","type":"int64"} ] },
                { "id": "derived", "type": "virtual", "key": ["dir", "name"],
                  "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
                  "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] } ],
              "panels": [ { "id": "p", "title": "P", "view":
                { "id": "v", "type": "table", "table": "derived",
                  "params": { "f": { "scopes": "dir" } } } } ] }""";

        final List<MetadataError> errors = new MetadataValidator().validate(json);
        assertTrue(errors.isEmpty(), () -> "a scoped virtual table does not PUBLISH: " + errors);
        assertNotNull(parse(json).virtualTables().get("derived"),
                "a scoped virtual table does not RECONCILE");
    }

    /**
     * A `union` past the head: reconcile has always refused it and publish never said so, which is
     * the #138 shape in the other direction — a document that publishes clean and fails to load.
     * Closed because the scope rules now lean on it: `inputs[]` is read only at the head, so a union
     * anywhere else would have its members unchecked by every rule that looks at a stage's inputs.
     */
    @Test
    void aUnionPastTheHeadIsRefusedByBOTHGates() {
        final String json = definition("""
                { "op": "filter", "input": "eu", "expr": "true" },
                { "op": "union", "inputs": ["eu", "us"] }""")
                .replace("\"metadataVersion\": \"1.0\"", "\"metadataVersion\": \"1.17\"");
        assertTrue(new MetadataValidator().validate(json).stream()
                        .anyMatch(e -> e.message().contains("must be the head")),
                "publish must refuse what reconcile has always refused");
        assertTrue(org.junit.jupiter.api.Assertions
                        .assertThrows(IllegalArgumentException.class, () -> parse(json))
                        .getMessage().contains("must be the head"),
                "and reconcile still does");
    }

    /**
     * A mid-pipeline `input`: the same asymmetry as the union above, and the one `ParamMap`'s own
     * javadoc names. A stage past the head reads the PIPELINE, not a table, so an `input` there
     * names nothing it consumes — reconcile has always thrown, publish said nothing.
     */
    @Test
    void aMidPipelineInputIsRefusedByBOTHGates() {
        final String json = definition("""
                { "op": "filter", "input": "eu", "expr": "true" },
                { "op": "filter", "input": "eu", "expr": "px > 1.0" }""")
                .replace("\"metadataVersion\": \"1.0\"", "\"metadataVersion\": \"1.17\"");
        assertTrue(new MetadataValidator().validate(json).stream()
                        .anyMatch(e -> e.message().contains("only the first pipeline stage")),
                "publish must refuse what reconcile has always refused");
        assertTrue(org.junit.jupiter.api.Assertions
                        .assertThrows(IllegalArgumentException.class, () -> parse(json))
                        .getMessage().contains("only the first pipeline stage"),
                "and reconcile still does");
    }

    private static VirtualTableCatalog parse(final String json) {
        try {
            final VirtualTableCatalog catalog =
                    VirtualTableSpecParser.parse(MAPPER.readTree(json));
            // #188 made `parse` record a refusal PER TABLE instead of throwing on the first one.
            // These cases assert "this document is refused, with this message", which is still
            // exactly what they assert — so the helper translates the new representation into the
            // old assertion rather than reshaping every call site. A test that wants to see the
            // per-table map asks the catalog directly.
            if (!catalog.refusals().isEmpty()) {
                throw new IllegalArgumentException(String.join("; ", catalog.refusals().values()));
            }
            return catalog;
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Two same-shaped sources (plus one keyed differently) and a virtual table over {@code pipeline}. */
    private static String definition(final String pipeline) {
        return """
            { "metadataVersion": "1.0",
              "app": { "id": "coherence-app", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p" } ],
              "tables": [
                { "id": "eu", "type": "source", "source": "s", "key": ["id"],
                  "columns": [ {"id":"id","type":"string"}, {"id":"px","type":"decimal"} ] },
                { "id": "us", "type": "source", "source": "s", "key": ["id"],
                  "columns": [ {"id":"id","type":"string"}, {"id":"px","type":"decimal"} ] },
                { "id": "by-name", "type": "source", "source": "s", "key": ["px"],
                  "columns": [ {"id":"id","type":"string"}, {"id":"px","type":"decimal"} ] },
                { "id": "derived", "type": "virtual", "key": ["id"],
                  "pipeline": [ %s ] }
              ] }""".formatted(pipeline);
    }
}
