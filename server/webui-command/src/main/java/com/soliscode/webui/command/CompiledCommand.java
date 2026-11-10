package com.soliscode.webui.command;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.soliscode.webui.metadata.CommandRules;

/**
 * A metadata command compiled for routing (command-router.md §Validation): the resolved target
 * (source + adapter group), the deadline, the required-role set, the precompiled parameter validators,
 * the ids of sensitive parameters (redacted from audit), and the tables a successful result re-reads
 * (#316, command-router.md §Refresh on success; empty below metadataVersion 1.29). Immutable; built by
 * {@link CommandCatalog}.
 *
 * @param commandId the command's metadata id
 * @param sourceId the data source the command targets
 * @param adapterGroup the adapter group that owns {@code sourceId}, which the command is sent to
 * @param timeoutMs the command's deadline after ACK, in milliseconds; always positive
 * @param requiredRoles the roles of which the caller needs at least one; empty means open to everyone
 * @param params the validators for the declared parameters, in declaration order
 * @param sensitiveParamIds the ids of parameters removed from the audit record
 * @param refreshes the tables re-read after a successful result
 */
public record CompiledCommand(String commandId, String sourceId, String adapterGroup, long timeoutMs,
        Set<String> requiredRoles, List<ParamValidator> params, Set<String> sensitiveParamIds,
        List<CommandRules.Refresh> refreshes) {

    /**
     * Validates the command and copies its collections immutably.
     *
     * @param commandId the command's metadata id
     * @param sourceId the targeted data source
     * @param adapterGroup the adapter group owning the source
     * @param timeoutMs the deadline, in milliseconds
     * @param requiredRoles the roles of which the caller needs one
     * @param params the parameter validators
     * @param sensitiveParamIds the parameter ids redacted from audit
     * @param refreshes the tables re-read on success
     * @throws NullPointerException if any object component is null, or a collection holds a null
     * @throws IllegalArgumentException if {@code commandId}, {@code sourceId} or {@code adapterGroup} is
     *     blank, or {@code timeoutMs} is not positive
     */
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
        refreshes = List.copyOf(Objects.requireNonNull(refreshes, "refreshes"));
    }
}
