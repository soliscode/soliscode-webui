package com.soliscode.webui.command;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A metadata command compiled for routing (command-router.md §Validation): the resolved target
 * (source + adapter group), the deadline, the required-role set, the precompiled parameter validators,
 * and the ids of sensitive parameters (redacted from audit). Immutable; built by {@link CommandCatalog}.
 */
public record CompiledCommand(String commandId, String sourceId, String adapterGroup, long timeoutMs,
        Set<String> requiredRoles, List<ParamValidator> params, Set<String> sensitiveParamIds) {

    public CompiledCommand {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(adapterGroup, "adapterGroup");
        if (commandId.isBlank() || sourceId.isBlank() || adapterGroup.isBlank()) {
            throw new IllegalArgumentException("commandId, sourceId and adapterGroup must not be blank");
        }
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be positive: " + timeoutMs);
        }
        requiredRoles = Set.copyOf(Objects.requireNonNull(requiredRoles, "requiredRoles"));
        params = List.copyOf(Objects.requireNonNull(params, "params"));
        sensitiveParamIds = Set.copyOf(Objects.requireNonNull(sensitiveParamIds, "sensitiveParamIds"));
    }
}
