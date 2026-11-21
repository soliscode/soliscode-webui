/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.CommandRules;

/**
 * An immutable snapshot of an application's commands compiled for routing (command-router.md): the
 * Command Router looks commands up here and atomically swaps the whole catalog on metadata activation.
 * {@link #compile} parses the validated Application Definition and <em>fails closed</em> — a command
 * whose source/adapter-group can't be resolved, with a non-positive timeout, or with an unknown
 * parameter type is rejected rather than silently dropped. The declaration rules are
 * {@link CommandRules}, the ones publish enforces too (#313), so a document that publishes compiles.
 */
public final class CommandCatalog {

    /** A catalog with no commands: every lookup misses, so every submission is rejected as unknown. */
    public static final CommandCatalog EMPTY = new CommandCatalog(Map.of());

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, CompiledCommand> byId;

    /**
     * A catalog over already-compiled commands; the map is copied, so later changes to it are not seen.
     *
     * @param commands the compiled commands keyed by command id; neither keys nor values may be null
     * @throws NullPointerException if {@code commands}, or any key or value in it, is null
     */
    public CommandCatalog(final Map<String, CompiledCommand> commands) {
        this.byId = Map.copyOf(commands);
    }

    /**
     * Looks up a command by id.
     *
     * @param commandId the command id from a submission
     * @return the compiled command, or empty if this catalog has no command with that id
     */
    public Optional<CompiledCommand> find(final String commandId) {
        return Optional.ofNullable(byId.get(commandId));
    }

    /**
     * The number of commands in this catalog.
     *
     * @return the command count; 0 for {@link #EMPTY}
     */
    public int size() {
        return byId.size();
    }

    /**
     * Compile every command in {@code app} into the catalog (fails closed on any unresolvable command).
     *
     * @param app the validated Application Definition whose {@code commands} are compiled
     * @return a catalog of every command in {@code app}
     * @throws IllegalArgumentException if the definition's JSON is null or invalid, breaks a
     *     {@link CommandRules} rule, has a non-array {@code commands}, or declares a command with a blank id
     *     or source, an unknown source, a duplicate id, or a parameter with a blank id, an unknown type, or a
     *     non-finite numeric bound
     * @throws NullPointerException if {@code app} is null
     */
    public static CommandCatalog compile(final AppDefinition app) {
        final JsonNode root = parse(app.json());
        CommandRules.check(root, (path, message) -> {
            throw new IllegalArgumentException(message);
        });
        final Map<String, String> adapterGroupBySource = new HashMap<>();
        for (final JsonNode source : root.path("dataSources")) {
            final String id = source.path("id").asText("");
            if (!id.isEmpty()) {
                adapterGroupBySource.put(id, source.path("adapterGroup").asText(""));
            }
        }
        // Publish refuses a non-array `commands`; refused here too, so the compile fails closed on its own
        // rather than compiling an object's values that CommandRules (arrays only) never checked.
        final JsonNode list = root.path("commands");
        if (!list.isMissingNode() && !list.isNull() && !list.isArray()) {
            throw new IllegalArgumentException("'commands' must be an array");
        }
        final Function<JsonNode, List<CommandRules.Refresh>> refreshes = CommandRules.refreshResolver(root);
        final Map<String, CompiledCommand> commands = new LinkedHashMap<>();
        for (final JsonNode command : list) {
            final CompiledCommand compiled = compileCommand(command, adapterGroupBySource, refreshes);
            if (commands.put(compiled.commandId(), compiled) != null) {
                throw new IllegalArgumentException("duplicate command id: " + compiled.commandId());
            }
        }
        return new CommandCatalog(commands);
    }

    private static CompiledCommand compileCommand(final JsonNode command,
            final Map<String, String> adapterGroupBySource,
            final Function<JsonNode, List<CommandRules.Refresh>> refreshes) {
        final String id = command.path("id").asText("");
        final String sourceId = command.path("source").asText("");
        if (id.isBlank() || sourceId.isBlank()) {
            throw new IllegalArgumentException("command requires a non-blank 'id' and 'source'");
        }
        if (!adapterGroupBySource.containsKey(sourceId)) {
            throw new IllegalArgumentException("command '" + id + "' targets unknown source '" + sourceId + "'");
        }
        // CommandRules has refused a blank adapter group and a non-positive timeout.
        final String adapterGroup = adapterGroupBySource.get(sourceId);
        final long timeoutMs = command.path("timeoutMs").asLong();
        final Set<String> roles = new LinkedHashSet<>();
        command.path("requiredRoles").forEach(role -> roles.add(role.asText()));
        final List<ParamValidator> params = new ArrayList<>();
        final Set<String> sensitive = new LinkedHashSet<>();
        for (final JsonNode param : command.path("params")) {
            final ParamValidator validator = compileParam(id, param);
            params.add(validator);
            if (param.path("sensitive").asBoolean(false)) {
                sensitive.add(validator.id());
            }
        }
        return new CompiledCommand(id, sourceId, adapterGroup, timeoutMs, roles, params, sensitive,
                refreshes.apply(command), ParamRuleSet.compile(command.path("params")));
    }

    private static ParamValidator compileParam(final String commandId, final JsonNode param) {
        final String id = param.path("id").asText("");
        final String typeName = param.path("type").asText("");
        final boolean required = param.path("required").asBoolean(false);
        if ("list".equals(typeName)) {
            // A list param (#67): the element validator uses this same declaration retyped to `items` (so a
            // list of enums reuses `values`, a list of numbers reuses the bounds — per element), and each
            // element must be present. `items` scalarity is enforced at publish (MetadataValidator).
            final ParamValidator element =
                    compileScalar(commandId, id, param.path("items").asText(""), param, true);
            return ParamValidator.list(id, required, element);
        }
        return compileScalar(commandId, id, typeName, param, required);
    }

    private static ParamValidator compileScalar(final String commandId, final String id,
            final String typeName, final JsonNode param, final boolean required) {
        final FieldType type = fieldType(commandId, id, typeName);
        // CommandRules has refused non-string or missing enum values and misplaced or inverted bounds.
        final Set<String> enumValues = new LinkedHashSet<>();
        if ("enum".equals(typeName)) {
            param.path("values").forEach(value -> enumValues.add(value.asText()));
        }
        final BigDecimal minimum = bound(param.get("minimum"));
        final BigDecimal maximum = bound(param.get("maximum"));
        return ParamValidator.scalar(id, type, required, enumValues, minimum, maximum);
    }

    private static @Nullable BigDecimal bound(final @Nullable JsonNode value) {
        return value == null || value.isNull() ? null : CommandRules.boundValue(value);
    }

    private static FieldType fieldType(final String commandId, final String paramId, final String typeName) {
        return switch (typeName) {
            case "string" -> FieldType.STRING;
            case "enum" -> FieldType.STRING;
            case "int64" -> FieldType.INT64;
            case "float64" -> FieldType.FLOAT64;
            case "decimal" -> FieldType.DECIMAL;
            case "bool" -> FieldType.BOOL;
            case "timestamp" -> FieldType.TIMESTAMP;
            default -> throw new IllegalArgumentException(
                    "command '" + commandId + "' param '" + paramId + "' has unknown type '" + typeName + "'");
        };
    }

    private static JsonNode parse(final String json) {
        try {
            return JSON.readTree(json);
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException("invalid application definition JSON: " + e.getMessage(), e);
        }
    }
}
