/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The record-view {@code params} and param-{@code control} refusals {@code metadata/vectors/view-params/}
 * leaves untaken (ADR-0033): each pins path and message, and the virtual-table cases pin that a rule
 * needing a schema skips rather than misfires.
 */
final class ViewParamsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** {@code t}: source, keyed on {@code id}; {@code v}: virtual (no schema), keyed on {@code id}. */
    private static final Map<String, Map<String, String>> COLUMNS = new HashMap<>();

    static {
        COLUMNS.put("t", Map.of("id", "string", "name", "string"));
        COLUMNS.put("v", null);
    }

    private final List<String> errors = new ArrayList<>();

    private void check(final String view) {
        try {
            ViewParams.check(MAPPER.readTree(view), "/v", "record", Set.of("t", "v"), COLUMNS,
                    Map.of("t", List.of("id"), "v", List.of("id")), "1.15",
                    (path, message) -> errors.add(path + ": " + message));
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** A record view over {@code t} whose {@code id} param carries {@code control}. */
    private void checkControl(final String control) {
        check("{ \"type\": \"record\", \"table\": \"t\", \"params\": { \"pid\": { \"scopes\": \"id\", \"control\": "
                + control + " } } }");
    }

    @Test
    void aRecordViewNeedsADeclaredTable() {
        check("{ \"type\": \"record\", \"params\": { \"pid\": { \"scopes\": \"id\" } } }");
        check("{ \"type\": \"record\", \"table\": \"nope\", \"params\": { \"pid\": { \"scopes\": \"id\" } } }");

        // An undeclared table has no key[] and no schema, so the params rules have nothing to check against.
        assertEquals(List.of("/v/table: a record view requires a 'table'", "/v/table: unknown table: nope"), errors);
    }

    @Test
    void paramsMustBeANonEmptyObject() {
        check("{ \"type\": \"record\", \"table\": \"t\", \"params\": {} }");
        check("{ \"type\": \"record\", \"table\": \"t\", \"params\": [] }");

        assertEquals(List.of("/v/params: params must be a non-empty object",
                "/v/params: params must be a non-empty object"), errors);
    }

    @Test
    void eachParamNeedsANameAndAScopesColumnOfTheTable() {
        check("{ \"type\": \"record\", \"table\": \"t\", \"params\": { \"\": { \"scopes\": \"id\" },"
                + " \"a\": {}, \"b\": { \"scopes\": \"nope\" }, \"pid\": { \"scopes\": \"id\" } } }");

        assertEquals(List.of("/v/params: a param name must be a non-empty string",
                "/v/params/a/scopes: a param requires a 'scopes' column",
                "/v/params/b/scopes: column 'nope' not found on table 't'"), errors);
    }

    @Test
    void aVirtualTableSkipsTheScopesColumnCheck() {
        check("{ \"type\": \"record\", \"table\": \"v\", \"params\": { \"pid\": { \"scopes\": \"id\" },"
                + " \"other\": { \"scopes\": \"undeclared\" } } }");

        assertEquals(List.of(), errors);
    }

    @Test
    void aControlMustBeAnObjectWithAChoiceSource() {
        checkControl("5");
        checkControl("{ \"kind\": \"dropdown\", \"from\": 5 }");

        assertEquals(List.of("/v/params/pid/control: a param control must be an object",
                "/v/params/pid/control/from: a param control requires a 'from' choice source"), errors);
    }

    @Test
    void aChoiceSourceNamesItsColumnsOrderAndABoundedLimit() {
        checkControl("{ \"kind\": \"dropdown\", \"from\": { \"table\": \"t\", \"value\": \"\", \"label\": \"name\","
                + " \"orderBy\": { \"column\": \"nope\", \"direction\": \"asc\" },"
                + " \"limit\": 100000000000000000000 } }");

        assertEquals(List.of("/v/params/pid/control/from/value: a choice source requires a 'value' column",
                "/v/params/pid/control/from/orderBy/column: column 'nope' not found on table 't'",
                "/v/params/pid/control/from/limit: a choice source requires an integer 'limit' in 1..1000"), errors);
    }

    @Test
    void aVirtualChoiceTableSkipsItsColumnChecks() {
        checkControl("{ \"kind\": \"dropdown\", \"from\": { \"table\": \"v\", \"value\": \"a\", \"label\": \"b\","
                + " \"orderBy\": { \"column\": \"c\", \"direction\": \"desc\" }, \"limit\": 10 } }");

        assertEquals(List.of(), errors);
    }

    @Test
    void aNullControlIsLinkDrivenOnly() {
        checkControl("null");

        assertEquals(List.of(), errors);
    }

    @Test
    void aChoiceSourceWithNoTableIsUnknown() {
        checkControl("{ \"kind\": \"dropdown\", \"from\": {} }");

        assertEquals(List.of("/v/params/pid/control/from/table: unknown table: "), errors);
    }

    @Test
    void aChoiceLimitIsAnIntegerInRange() {
        for (final String limit : List.of("\"10\"", "0", "1001")) {
            checkControl("{ \"kind\": \"dropdown\", \"from\": { \"table\": \"t\", \"value\": \"id\","
                    + " \"label\": \"name\", \"orderBy\": { \"column\": \"name\", \"direction\": \"asc\" },"
                    + " \"limit\": " + limit + " } }");
        }

        assertEquals(List.of("/v/params/pid/control/from/limit: a choice source requires an integer 'limit' in 1..1000",
                "/v/params/pid/control/from/limit: a choice source requires an integer 'limit' in 1..1000",
                "/v/params/pid/control/from/limit: a choice source requires an integer 'limit' in 1..1000"), errors);
    }
}
