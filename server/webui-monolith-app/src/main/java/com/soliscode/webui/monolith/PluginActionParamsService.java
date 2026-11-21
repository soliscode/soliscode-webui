/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.command.CompiledCommand;
import com.soliscode.webui.command.ParamValidator;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.plugin.host.CommandBridge;
import com.soliscode.webui.plugin.host.call.PluginCall;

/**
 * Routes a §7 parameter request to the plugin that owns the action's target command (ADR-0029 §8,
 * #148 slice 7).
 *
 * <p><strong>The route is action → target command → source → running instance.</strong> An action's
 * own scope (global, panel, view, row) is a UI fact and says nothing about which plugin owns it, so
 * the routing goes through the command. The action id still travels to the plugin — it is what the
 * plugin is being asked about — but it is not what selects the plugin.
 *
 * <p><strong>The source arrives with the request; the catalog is only asked for the schema.</strong>
 * Both come from the active metadata, but not necessarily the same activation of it: the request was
 * admitted against one snapshot, and a republish can land before this runs. Which half that matters
 * for is not symmetric. Getting the SOURCE from a newer document would send the answer to a different
 * plugin than the one the client is about to invoke, so it rides on the request, resolved from the
 * snapshot that proved the action exists. The param SCHEMA is deliberately read live, because the
 * answer is about to be submitted as a command and submission validates against the live catalog —
 * validating here against anything else would reject values the command will accept, and accept
 * values it will reject.
 *
 * <p><strong>Every failure fails ONE surface.</strong> A dropdown that cannot list its options, or a
 * form that cannot prefill, shows its declared fallback and an error; nothing here can fail a session.
 * The codes are distinct because the causes are: a command that no longer exists, a source that is
 * restarting or unelected, an instance that services no actions, and a plugin that answered something
 * its own command would reject are four different operator problems.
 *
 * <p><strong>A plugin's answer is checked before it is believed.</strong> A servicer is plugin code
 * running with the deployment's trust, and the answer becomes what a user's form is prefilled with —
 * so a default naming a parameter the command does not declare, a value that parameter's own
 * validator rejects, or an option list past what any control can show is refused here rather than
 * delivered. Half-filling a form with a value the command will later reject is worse than saying so.
 */
final class PluginActionParamsService implements ActionParamsService {

    /**
     * The most options one parameter may offer. Far past any usable dropdown, so it bounds a runaway
     * plugin rather than constraining a real one — the point is that the reply has a ceiling at all.
     */
    static final int MAX_OPTIONS_PER_PARAM = 500;

    /** The message of a plugin failure that set a code and no message. */
    static final String NO_REASON = "the plugin gave no reason";

    private final Supplier<CommandCatalog> catalog;

    private final CommandBridge.SourceResolver sources;

    /**
     * @param commandCatalog the LIVE catalog, read per request — metadata activation swaps it, and a
     *     snapshot taken at construction would answer about a document the session no longer serves
     * @param sourceResolver source id → currently-active instance (the plugin host's own accessor)
     */
    PluginActionParamsService(final Supplier<CommandCatalog> commandCatalog,
            final CommandBridge.SourceResolver sourceResolver) {
        this.catalog = commandCatalog;
        this.sources = sourceResolver;
    }

    @Override
    public Answer resolve(final Request request) {
        final CompiledCommand command = catalog.get().find(request.commandId()).orElse(null);
        if (command == null) {
            // A republish landing between the admission and here. Transient, and reported as the
            // action being gone rather than as a plugin fault, because that is what happened.
            return Answer.failed("ACTION_PARAMS_UNKNOWN_ACTION",
                    "no command '" + request.commandId() + "' in the active metadata");
        }
        final Optional<Plugin> active = sources.activePlugin(request.sourceId());
        if (active.isEmpty()) {
            return Answer.failed("ACTION_PARAMS_SOURCE_UNAVAILABLE",
                    "no running source '" + request.sourceId() + "'");
        }
        if (!(active.get() instanceof final ActionPlugin plugin)) {
            // The deployment services action parameters — this action's plugin does not. Distinct from
            // ACTION_PARAMS_UNAVAILABLE, which is the whole deployment saying no.
            return Answer.failed("ACTION_PARAMS_NOT_SERVICED",
                    "source '" + request.sourceId() + "' services no action parameters");
        }
        // The eleventh host->plugin crossing, and the one outside webui-plugin-host (#221) — which is
        // why PluginCall is public API of that module rather than package-private to it.
        final ActionPlugin.ActionParams answer = PluginCall.call(plugin,
                () -> plugin.params(new ActionPlugin.ActionParamsRequest(
                        request.actionId(), request.tableRef(), request.selectionKeys())));
        if (answer == null) {
            return Answer.failed("ACTION_PARAMS_FAILED", "the plugin answered nothing");
        }
        // Read once: `isFailure()` is whether the code is set. A plugin can build a failure with a code and
        // no message (the record's constructor is public), and the code is what the client acts on, so it
        // passes through with a message saying the plugin gave none.
        final String errorCode = answer.errorCode();
        if (errorCode != null) {
            final String errorMessage = answer.errorMessage();
            return Answer.failed(errorCode, errorMessage == null ? NO_REASON : errorMessage);
        }
        final String violation = check(command, answer);
        return violation == null
                ? Answer.of(answer.defaults(), answer.options())
                : Answer.failed("ACTION_PARAMS_INVALID", violation);
    }

    /** The first thing wrong with a plugin's answer, or null if there is nothing wrong with it. */
    private static @Nullable String check(final CompiledCommand command, final ActionPlugin.ActionParams answer) {
        for (final Map.Entry<String, Object> entry : answer.defaults().entrySet()) {
            final ParamValidator param = paramOf(command, entry.getKey());
            if (param == null) {
                return "default for unknown parameter '" + entry.getKey() + "' of command "
                        + command.commandId();
            }
            final Optional<String> rejected = param.validate(entry.getValue());
            if (rejected.isPresent()) {
                return "default for '" + entry.getKey() + "' is not valid for that parameter: "
                        + rejected.get();
            }
        }
        for (final Map.Entry<String, List<String>> entry : answer.options().entrySet()) {
            final ParamValidator param = paramOf(command, entry.getKey());
            if (param == null) {
                return "options for unknown parameter '" + entry.getKey() + "' of command "
                        + command.commandId();
            }
            if (entry.getValue().size() > MAX_OPTIONS_PER_PARAM) {
                return "parameter '" + entry.getKey() + "' offered " + entry.getValue().size()
                        + " options; the limit is " + MAX_OPTIONS_PER_PARAM;
            }
            for (final String option : entry.getValue()) {
                // EVERY option through the parameter's own validator, exactly as a default goes. An
                // option is a value the user is about to pick, so a list the command would reject is
                // a dropdown whose every choice fails on submit — the same defect as a bad default,
                // and checking only the param's NAME and the list's LENGTH could not see it. This is
                // also what confines options to parameters a string can actually be a value of: an
                // enum's declared set, or a string.
                final Optional<String> rejected = param.validate(option);
                if (rejected.isPresent()) {
                    return "option '" + option + "' for '" + entry.getKey()
                            + "' is not valid for that parameter: " + rejected.get();
                }
            }
        }
        return null;
    }

    private static @Nullable ParamValidator paramOf(final CompiledCommand command, final String paramId) {
        for (final ParamValidator param : command.params()) {
            if (param.id().equals(paramId)) {
                return param;
            }
        }
        return null;
    }
}
