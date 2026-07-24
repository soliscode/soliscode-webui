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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.metadata.AppDefinition;

/**
 * An immutable snapshot of an application's commands compiled for routing (command-router.md): the
 * Command Router looks commands up here and atomically swaps the whole catalog on metadata activation.
 * {@link #compile} parses the validated Application Definition and <em>fails closed</em> — a command
 * whose source/adapter-group can't be resolved, with a non-positive timeout, or with an unknown
 * parameter type is rejected rather than silently dropped.
 */
public final class CommandCatalog {

    public static final CommandCatalog EMPTY = new CommandCatalog(Map.of());

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, CompiledCommand> byId;

    public CommandCatalog(final Map<String, CompiledCommand> commands) {
        this.byId = Map.copyOf(commands);
    }

    public Optional<CompiledCommand> find(final String commandId) {
        return Optional.ofNullable(byId.get(commandId));
    }

    public int size() {
        return byId.size();
    }

    /** Compile every command in {@code app} into the catalog (fails closed on any unresolvable command). */
    public static CommandCatalog compile(final AppDefinition app) {
        final JsonNode root = parse(app.json());
        final Map<String, String> adapterGroupBySource = new HashMap<>();
        for (final JsonNode source : root.path("dataSources")) {
            final String id = source.path("id").asText("");
            if (!id.isEmpty()) {
                adapterGroupBySource.put(id, source.path("adapterGroup").asText(""));
            }
        }
        final Map<String, CompiledCommand> commands = new LinkedHashMap<>();
        for (final JsonNode command : root.path("commands")) {
            final CompiledCommand compiled = compileCommand(command, adapterGroupBySource);
            if (commands.put(compiled.commandId(), compiled) != null) {
                throw new IllegalArgumentException("duplicate command id: " + compiled.commandId());
            }
        }
        return new CommandCatalog(commands);
    }

    private static CompiledCommand compileCommand(final JsonNode command,
            final Map<String, String> adapterGroupBySource) {
        final String id = command.path("id").asText("");
        final String sourceId = command.path("source").asText("");
        if (id.isBlank() || sourceId.isBlank()) {
            throw new IllegalArgumentException("command requires a non-blank 'id' and 'source'");
        }
        if (!adapterGroupBySource.containsKey(sourceId)) {
            throw new IllegalArgumentException("command '" + id + "' targets unknown source '" + sourceId + "'");
        }
        final String adapterGroup = adapterGroupBySource.get(sourceId);
        if (adapterGroup.isBlank()) {
            throw new IllegalArgumentException(
                    "command '" + id + "' source '" + sourceId + "' has no adapterGroup");
        }
        final long timeoutMs = command.path("timeoutMs").asLong(0);
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("command '" + id + "' requires a positive timeoutMs");
        }
        final Set<String> roles = new LinkedHashSet<>();
        command.path("requiredRoles").forEach(role -> roles.add(role.asText()));
        final List<ParamValidator> params = new ArrayList<>();
        final Set<String> paramIds = new LinkedHashSet<>();
        final Set<String> sensitive = new LinkedHashSet<>();
        for (final JsonNode param : command.path("params")) {
            final ParamValidator validator = compileParam(id, param);
            if (!paramIds.add(validator.id())) {
                throw new IllegalArgumentException("command '" + id + "' has duplicate param id: " + validator.id());
            }
            params.add(validator);
            if (booleanField(param, "sensitive", id, validator.id())) {
                sensitive.add(validator.id());
            }
        }
        return new CompiledCommand(id, sourceId, adapterGroup, timeoutMs, roles, params, sensitive);
    }

    private static ParamValidator compileParam(final String commandId, final JsonNode param) {
        final String id = param.path("id").asText("");
        final String typeName = param.path("type").asText("");
        final boolean required = booleanField(param, "required", commandId, id);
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
        final Set<String> enumValues = new LinkedHashSet<>();
        if ("enum".equals(typeName)) {
            for (final JsonNode value : param.path("values")) {
                if (!value.isTextual()) {
                    throw new IllegalArgumentException(
                            "command '" + commandId + "' enum param '" + id + "' values must be strings");
                }
                enumValues.add(value.asText());
            }
            if (enumValues.isEmpty()) {
                throw new IllegalArgumentException(
                        "command '" + commandId + "' enum param '" + id + "' requires non-empty 'values'");
            }
        }
        final boolean numeric = type == FieldType.INT64 || type == FieldType.FLOAT64 || type == FieldType.DECIMAL;
        final BigDecimal minimum = numericBound(param, "minimum", commandId, id, numeric);
        final BigDecimal maximum = numericBound(param, "maximum", commandId, id, numeric);
        if (minimum != null && maximum != null && minimum.compareTo(maximum) > 0) {
            throw new IllegalArgumentException(
                    "command '" + commandId + "' param '" + id + "' has minimum > maximum");
        }
        return ParamValidator.scalar(id, type, required, enumValues, minimum, maximum);
    }

    /** A boolean metadata field that must be a real boolean if present (fail closed on a typo). */
    private static boolean booleanField(final JsonNode node, final String field, final String commandId,
            final String paramId) {
        final JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return false;
        }
        if (!value.isBoolean()) {
            throw new IllegalArgumentException("command '" + commandId + "' param '" + paramId + "' field '"
                    + field + "' must be a boolean");
        }
        return value.booleanValue();
    }

    private static BigDecimal numericBound(final JsonNode param, final String field, final String commandId,
            final String paramId, final boolean numericType) {
        final JsonNode value = param.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!numericType) {
            throw new IllegalArgumentException("command '" + commandId + "' param '" + paramId + "' field '"
                    + field + "' applies only to numeric types");
        }
        if (!value.isNumber()) {
            throw new IllegalArgumentException("command '" + commandId + "' param '" + paramId + "' field '"
                    + field + "' must be a number");
        }
        return value.decimalValue();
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
