/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
 * @param rules the params' {@code visibleWhen}/{@code requiredWhen} rules (ADR-0055 D2; none below 1.34)
 */
public record CompiledCommand(String commandId, String sourceId, String adapterGroup, long timeoutMs,
        Set<String> requiredRoles, List<ParamValidator> params, Set<String> sensitiveParamIds,
        List<CommandRules.Refresh> refreshes, ParamRuleSet rules) {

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
     * @param rules the params' rules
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
        Objects.requireNonNull(rules, "rules");
    }

    /**
     * A command with no param rules (every param always visible, none required by a rule).
     *
     * @param id the command's metadata id
     * @param source the targeted data source
     * @param group the adapter group owning the source
     * @param timeout the deadline, in milliseconds
     * @param roles the roles of which the caller needs one
     * @param validators the parameter validators
     * @param sensitive the parameter ids redacted from audit
     * @param reread the tables re-read on success
     * @throws NullPointerException if any object component is null, or a collection holds a null
     * @throws IllegalArgumentException if {@code id}, {@code source} or {@code group} is blank, or
     *     {@code timeout} is not positive
     */
    public CompiledCommand(final String id, final String source, final String group, final long timeout,
            final Set<String> roles, final List<ParamValidator> validators, final Set<String> sensitive,
            final List<CommandRules.Refresh> reread) {
        this(id, source, group, timeout, roles, validators, sensitive, reread, ParamRuleSet.NONE);
    }
}
