/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.metadata.AppDefinition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compiling metadata commands into the catalog: resolution, the param-validator matrix, fail-closed. */
class CommandCatalogTest {

    private static final String OMS_SOURCE =
            "[{ \"id\": \"src.oms\", \"plugin\": \"p\", \"adapterGroup\": \"g\" }]";

    private static final String COMMANDS = """
        [{
          "id": "cmd.submit-order", "title": "Submit Order", "source": "src.oms", "timeoutMs": 5000,
          "unknownOutcomeGuidance": "check the blotter", "requiredRoles": ["trader"],
          "params": [
            { "id": "symbol", "type": "string", "required": true },
            { "id": "side", "type": "enum", "values": ["BUY", "SELL"], "required": true },
            { "id": "qty", "type": "int64", "required": true, "minimum": 1 },
            { "id": "limitPrice", "type": "decimal", "sensitive": true }
          ]
        }]""";

    private static AppDefinition app(final String dataSources, final String commands) {
        final String json = """
            { "metadataVersion": "1.0", "app": { "id": "market-app", "version": "1.0.0" },
              "dataSources": %s, "commands": %s }""".formatted(dataSources, commands);
        return new AppDefinition("market-app", "1.0.0", "etag", json);
    }

    private static AppDefinition validApp() {
        return app("[{ \"id\": \"src.oms\", \"plugin\": \"soliscode.sql\", \"adapterGroup\": \"oms-adapters\" }]",
                COMMANDS);
    }

    @Test
    void compilesCommandsResolvingTheAdapterGroup() {
        final CommandCatalog catalog = CommandCatalog.compile(validApp());
        assertEquals(1, catalog.size());
        final CompiledCommand command = catalog.find("cmd.submit-order").orElseThrow();
        assertEquals("src.oms", command.sourceId());
        assertEquals("oms-adapters", command.adapterGroup());
        assertEquals(5000, command.timeoutMs());
        assertEquals(java.util.Set.of("trader"), command.requiredRoles());
        assertEquals(4, command.params().size());
        assertEquals(java.util.Set.of("limitPrice"), command.sensitiveParamIds());
    }

    @Test
    void enforcesTheParamValidatorMatrix() {
        final CompiledCommand command = CommandCatalog.compile(validApp()).find("cmd.submit-order").orElseThrow();
        final Map<String, ParamValidator> byId = command.params().stream()
                .collect(Collectors.toMap(ParamValidator::id, Function.identity()));

        assertTrue(byId.get("symbol").validate(null).isPresent(), "required string missing");
        assertTrue(byId.get("symbol").validate("AAPL").isEmpty(), "valid string");
        assertTrue(byId.get("side").validate("HOLD").isPresent(), "enum not in values");
        assertTrue(byId.get("side").validate("BUY").isEmpty(), "enum in values");
        assertTrue(byId.get("qty").validate(0L).isPresent(), "below minimum");
        assertTrue(byId.get("qty").validate(5L).isEmpty(), "in range");
        assertTrue(byId.get("qty").validate("nope").isPresent(), "wrong type");
        assertTrue(byId.get("limitPrice").validate(null).isEmpty(), "optional absent");
        assertTrue(byId.get("limitPrice").validate(new BigDecimal("1.50")).isEmpty(), "valid decimal");
    }

    @Test
    void emptyCatalogFindsNothing() {
        assertFalse(CommandCatalog.EMPTY.find("anything").isPresent());
    }

    @Test
    void failsClosedOnUnknownSource() {
        final AppDefinition app = app("[{ \"id\": \"src.other\", \"plugin\": \"p\", \"adapterGroup\": \"g\" }]",
                COMMANDS);   // command targets src.oms, which isn't declared
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(app));
    }

    @Test
    void failsClosedOnSourceWithoutAdapterGroup() {
        final AppDefinition app = app("[{ \"id\": \"src.oms\", \"plugin\": \"soliscode.sql\" }]", COMMANDS);
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(app));
    }

    @Test
    void failsClosedOnNonPositiveTimeout() {
        final String commands = COMMANDS.replace("\"timeoutMs\": 5000", "\"timeoutMs\": 0");
        final AppDefinition app = app(
                "[{ \"id\": \"src.oms\", \"plugin\": \"p\", \"adapterGroup\": \"g\" }]", commands);
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(app));
    }

    @Test
    void failsClosedOnUnknownParamType() {
        final String commands = COMMANDS.replace("\"type\": \"string\"", "\"type\": \"mystery\"");
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(appWith(commands)));
    }

    @Test
    void failsClosedOnDuplicateCommandId() {
        final String one = COMMANDS.substring(COMMANDS.indexOf('{'), COMMANDS.lastIndexOf('}') + 1);
        assertThrows(IllegalArgumentException.class,
                () -> CommandCatalog.compile(appWith("[" + one + "," + one + "]")));
    }

    @Test
    void failsClosedOnDuplicateParamId() {
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(appWith(
                "[{ \"id\": \"c\", \"source\": \"src.oms\", \"timeoutMs\": 1000, "
                + "\"params\": [{ \"id\": \"a\", \"type\": \"string\" }, { \"id\": \"a\", \"type\": \"int64\" }] }]")));
    }

    @Test
    void failsClosedOnNonBooleanSensitive() {
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(appWith(
                "[{ \"id\": \"c\", \"source\": \"src.oms\", \"timeoutMs\": 1000, "
                + "\"params\": [{ \"id\": \"a\", \"type\": \"string\", \"sensitive\": \"yes\" }] }]")));
    }

    @Test
    void failsClosedOnMinimumGreaterThanMaximum() {
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(appWith(
                "[{ \"id\": \"c\", \"source\": \"src.oms\", \"timeoutMs\": 1000, "
                + "\"params\": [{ \"id\": \"a\", \"type\": \"int64\", \"minimum\": 10, \"maximum\": 1 }] }]")));
    }

    @Test
    void nonFiniteFloatIsAValidationErrorNotAThrow() {
        final ParamValidator validator = ParamValidator.scalar("x", FieldType.FLOAT64, false, Set.of(), null, null);
        assertTrue(validator.validate(Double.NaN).isPresent());
        assertTrue(validator.validate(Double.POSITIVE_INFINITY).isPresent());
        assertTrue(validator.validate(1.5).isEmpty());
    }

    @Test
    void compilesAListParamAndValidatesElementsAgainstTheItemType() {
        // A list command param (#67): the value must be a List whose elements pass the item (int64) rules.
        final CompiledCommand command = CommandCatalog.compile(appWith(
                "[{ \"id\": \"bulk\", \"source\": \"src.oms\", \"timeoutMs\": 1000, "
                + "\"params\": [{ \"id\": \"qtys\", \"type\": \"list\", \"items\": \"int64\", "
                + "\"minimum\": 1, \"required\": true }] }]")).find("bulk").orElseThrow();
        final ParamValidator qtys = command.params().get(0);
        assertTrue(qtys.validate(java.util.List.of(5L, 10L)).isEmpty()); // all elements ≥ 1
        assertEquals("item 2 must be >= 1", qtys.validate(java.util.List.of(5L, 0L)).orElseThrow());
        assertEquals("must be a list", qtys.validate(5L).orElseThrow());
        assertEquals("is required", qtys.validate(java.util.List.of()).orElseThrow()); // required ⇒ ≥1
        // A hole (a null element, e.g. an unset wire FieldValue) is rejected, not silently dropped —
        // parity with the client contract (FieldValues preserves the null at its position).
        assertEquals("item 2 is required", qtys.validate(java.util.Arrays.asList(5L, null)).orElseThrow());
    }

    @Test
    void rejectsAMixedScalarAndListValidator() {
        // The record shapes are mutually exclusive: a validator carrying an `item` (list) must not also
        // declare a scalar `type`, or its scalar facets would be silently dead (validate() treats it a list).
        final ParamValidator element = ParamValidator.scalar("e", FieldType.STRING, true, Set.of(), null, null);
        assertThrows(IllegalArgumentException.class,
                () -> new ParamValidator("x", FieldType.STRING, false, Set.of(), null, null, element));
    }

    private static AppDefinition appWith(final String commands) {
        return app(OMS_SOURCE, commands);
    }
}
