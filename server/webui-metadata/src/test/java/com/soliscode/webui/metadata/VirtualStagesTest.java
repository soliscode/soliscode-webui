/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a pipeline STAGE may say about scope (ADR-0035 §5), decided at publish.
 *
 * <p>The rules here are all about one failure: a `paramMap` that reads as if it scopes something and
 * does not. Misspell the member and the stage publishes, reconciles, and serves every scope's rows
 * to every subscriber; key it by a table the stage never reads and the same thing happens with the
 * spelling correct. Neither leaves anything else in the document wrong, so nothing else can report
 * it — which is why publish, the gate that sees only the document, is where they belong.
 *
 * <p>What a map MEANS — which param, which column, whether the input declares it — needs the
 * compiled pipeline and is reconcile's, exactly as a union's key alignment is (doc 07).
 */
final class VirtualStagesTest {

    private static final String MAPPED =
            "{ \"op\": \"filter\", \"input\": \"files\", \"expr\": \"true\","
                    + " \"paramMap\": { \"files\": { \"dir\": {\"ref\": \"folder\"} } } }";

    private final MetadataValidator validator = new MetadataValidator();

    /** A `files` source and a virtual table whose single stage is `stage`, at `version`. */
    private static String doc(final String version, final String stage) {
        return """
                {
                  "metadataVersion": "%s",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [
                    { "id": "files", "type": "source", "source": "fs", "key": ["dir", "name"],
                      "params": [ { "id": "dir", "type": "string", "required": true } ],
                      "columns": [ { "id": "dir", "type": "string" },
                                   { "id": "name", "type": "string" } ] },
                    { "id": "other", "type": "source", "source": "fs", "key": ["name"],
                      "columns": [ { "id": "name", "type": "string" } ] },
                    { "id": "big", "type": "virtual", "key": ["dir", "name"],
                      "params": [ { "id": "folder", "column": "dir", "type": "string" } ],
                      "pipeline": [ %s ] } ]
                }
                """.formatted(version, stage);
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
    void aWellFormedParamMapPublishes() {
        accepts(doc("1.17", MAPPED));
    }

    @Test
    void aParamMapRequiresItsVersion() {
        rejects(doc("1.16", MAPPED), "requires metadataVersion 1.17");
    }

    /**
     * The rule the stage-member fence exists for: `paramMaps` is a scope that silently does not
     * happen. Nothing else in the document is wrong, and both gates pass it.
     */
    @Test
    void aMisspeltParamMapIsRefused() {
        rejects(doc("1.17", MAPPED.replace("\"paramMap\"", "\"paramMaps\"")),
                "a 'filter' stage has no 'paramMaps'");
    }

    /** ...but only from 1.17: an older document may carry members this list has not heard of. */
    @Test
    void theStageMemberFenceDoesNotReachBackwards() {
        // No virtual `params` here: those have their own 1.17 fence, and this is about the STAGE.
        accepts("""
                {
                  "metadataVersion": "1.16",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [
                    { "id": "files", "type": "source", "source": "fs", "key": ["dir", "name"],
                      "columns": [ { "id": "dir", "type": "string" },
                                   { "id": "name", "type": "string" } ] },
                    { "id": "big", "type": "virtual", "key": ["dir", "name"],
                      "pipeline": [ { "op": "filter", "input": "files", "expr": "true",
                                      "somethingOlder": 1 } ] } ]
                }
                """);
    }

    /** A map for a table this stage does not read scopes nothing, with the spelling correct. */
    @Test
    void aParamMapMustKeyAnInputOfItsOwnStage() {
        rejects(doc("1.17", MAPPED.replace("{ \"dir\": {\"ref\": \"folder\"} }",
                        "{ \"dir\": {\"ref\": \"folder\"} }, \"other\": { \"x\": {\"literal\": 1} }")),
                "this stage does not read 'other'");
    }

    /**
     * A value is one of two shapes, strictly. Each way of being lax fails silently: a bare string is
     * both a plausible reference and a plausible value (literals are permitted), a value carrying
     * both is a document disagreeing with itself, and an unknown member means nothing at all.
     */
    @Test
    void aParamMapValueIsARefOrALiteralAndNothingElse() {
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "\"$folder\"")),
                "is {\"ref\": \"<param>\"} or {\"literal\": <scalar>}");
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}",
                "{\"ref\": \"folder\", \"literal\": \"x\"}")), "not both");
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "{}")), "not neither");
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "{\"refs\": \"folder\"}")),
                "carries only 'ref' or 'literal'");
    }

    /** A scope is a tuple of SCALARS — a param's type is a column's type. */
    @Test
    void aLiteralIsAScalar() {
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "{\"literal\": {\"a\": 1}}")),
                "a 'literal' is a scalar");
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "{\"literal\": [1, 2]}")),
                "a 'literal' is a scalar");
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "{\"literal\": null}")),
                "a 'literal' is a scalar");
    }

    /** A `ref` names a param, so it is a non-blank string — never a number that would read as one. */
    @Test
    void aRefIsANonBlankName() {
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "{\"ref\": 7}")),
                "a 'ref' names a param of this table");
        rejects(doc("1.17", MAPPED.replace("{\"ref\": \"folder\"}", "{\"ref\": \"  \"}")),
                "a 'ref' names a param of this table");
    }

    /**
     * The map itself is an object keyed by INPUT TABLE. An array is the shape an author reaches for
     * when thinking "a list of mappings", and it carries no input name for anything to key on — so
     * every rule below it silently has nothing to look at.
     */
    @Test
    void aParamMapIsAnObjectKeyedByInput() {
        rejects(doc("1.17", MAPPED.replace("{ \"files\": { \"dir\": {\"ref\": \"folder\"} } }",
                        "[ { \"dir\": {\"ref\": \"folder\"} } ]")),
                "paramMap is an object keyed by input table id");
        rejects(doc("1.17", MAPPED.replace("{ \"files\": { \"dir\": {\"ref\": \"folder\"} } }",
                        "{ \"files\": \"folder\" }")),
                "a paramMap entry is an object keyed by that input's param id");
    }

    /** A `union` keys its inputs as an array, and its map must still reach them (#138's shape). */
    @Test
    void aUnionStageCarriesAParamMapToo() {
        accepts(doc("1.17", "{ \"op\": \"union\", \"inputs\": [\"files\", \"other\"],"
                + " \"paramMap\": { \"files\": { \"dir\": {\"ref\": \"folder\"} } } }"));
    }

    /** The positional rules reconcile enforces, refused at publish at the stage that breaks them. */
    @Test
    void onlyTheHeadStageReadsATableAndOnlyItMayBeAUnion() {
        final List<String> errors = validator.validate(doc("1.17", "{ \"op\": \"filter\", \"input\": \"files\","
                + " \"expr\": \"true\" }, { \"op\": \"filter\", \"input\": \"other\", \"expr\": \"true\" },"
                + " { \"op\": \"union\", \"inputs\": [\"files\", \"other\"] }")).stream()
                .map(e -> e.path() + ": " + e.message())
                .filter(e -> e.contains("pipeline/1") || e.contains("pipeline/2")).toList();
        assertEquals(List.of("/tables/2/pipeline/1/input: only the first pipeline stage may declare 'input'",
                "/tables/2/pipeline/2/op: a 'union' must be the head (first) pipeline stage"), errors);
    }

    @Test
    void aNullParamMapIsAbsent() {
        accepts(doc("1.17", "{ \"op\": \"filter\", \"input\": \"files\", \"expr\": \"true\","
                + " \"paramMap\": null }"));
    }
}
