package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.command.CompiledCommand;
import com.soliscode.webui.command.ParamValidator;
import com.soliscode.webui.plugin.host.CommandBridge;
import com.soliscode.webui.plugin.spi.ActionPlugin;
import com.soliscode.webui.plugin.spi.Plugin;

/**
 * Routes a §7 parameter request to the plugin that owns the action's target command (ADR-0029 §8,
 * #148 slice 7).
 *
 * <p><strong>The route is action → target command → source → running instance.</strong> An action's
 * own scope (global, panel, view, row) is a UI fact and says nothing about which plugin owns it, so
 * the routing goes through the command: the catalog knows the command's {@code source}, and the plugin
 * host knows which instance is currently serving that source. The action id still travels to the
 * plugin — it is what the plugin is being asked about — but it is not what selects the plugin.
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
            // The index and the catalog are compiled from the same document, so this is a republish
            // landing between them — transient, and honest to report as such.
            return Answer.failed("ACTION_PARAMS_UNKNOWN_ACTION",
                    "no command '" + request.commandId() + "' in the active metadata");
        }
        final Optional<Plugin> active = sources.activePlugin(command.sourceId());
        if (active.isEmpty()) {
            return Answer.failed("ACTION_PARAMS_SOURCE_UNAVAILABLE",
                    "no running source '" + command.sourceId() + "'");
        }
        if (!(active.get() instanceof final ActionPlugin plugin)) {
            // The deployment services action parameters — this action's plugin does not. Distinct from
            // ACTION_PARAMS_UNAVAILABLE, which is the whole deployment saying no.
            return Answer.failed("ACTION_PARAMS_NOT_SERVICED",
                    "source '" + command.sourceId() + "' services no action parameters");
        }
        final ActionPlugin.ActionParams answer = plugin.params(new ActionPlugin.ActionParamsRequest(
                request.actionId(), request.tableRef(), request.selectionKeys()));
        if (answer == null) {
            return Answer.failed("ACTION_PARAMS_FAILED", "the plugin answered nothing");
        }
        if (answer.isFailure()) {
            return Answer.failed(answer.errorCode(), answer.errorMessage());
        }
        final String violation = check(command, answer);
        return violation == null
                ? Answer.of(answer.defaults(), answer.options())
                : Answer.failed("ACTION_PARAMS_INVALID", violation);
    }

    /** The first thing wrong with a plugin's answer, or null if there is nothing wrong with it. */
    private static String check(final CompiledCommand command, final ActionPlugin.ActionParams answer) {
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
            if (paramOf(command, entry.getKey()) == null) {
                return "options for unknown parameter '" + entry.getKey() + "' of command "
                        + command.commandId();
            }
            if (entry.getValue().size() > MAX_OPTIONS_PER_PARAM) {
                return "parameter '" + entry.getKey() + "' offered " + entry.getValue().size()
                        + " options; the limit is " + MAX_OPTIONS_PER_PARAM;
            }
        }
        return null;
    }

    private static ParamValidator paramOf(final CompiledCommand command, final String paramId) {
        for (final ParamValidator param : command.params()) {
            if (param.id().equals(paramId)) {
                return param;
            }
        }
        return null;
    }
}
