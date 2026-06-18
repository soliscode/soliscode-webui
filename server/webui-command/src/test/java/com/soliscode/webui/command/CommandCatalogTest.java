package com.soliscode.webui.command;

import java.math.BigDecimal;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.metadata.AppDefinition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compiling metadata commands into the catalog: resolution, the param-validator matrix, fail-closed. */
class CommandCatalogTest {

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
        final AppDefinition app = app(
                "[{ \"id\": \"src.oms\", \"plugin\": \"p\", \"adapterGroup\": \"g\" }]", commands);
        assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(app));
    }
}
