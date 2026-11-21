/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.command.CompiledCommand;
import com.soliscode.webui.command.ParamValidator;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.protocol.ActionId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The §7→§8 route and its refusals (ADR-0029, #148 slice 7): action → target command → its source →
 * the running instance, and what a plugin is allowed to answer once it gets there.
 *
 * <p>Each refusal has its own code because each is a different operator problem, and a test per code
 * is the only thing that keeps them from collapsing into one over time.
 */
class PluginActionParamsServiceTest {

    private static final String ACTION = "row:panel.prices/view0#row-order";

    private static final CompiledCommand ORDER = new CompiledCommand("cmd.order", "prices-sim",
            "monolith", 5_000L, Set.of(),
            List.of(ParamValidator.scalar("symbol", FieldType.STRING, true, Set.of(), null, null),
                    ParamValidator.scalar("qty", FieldType.INT64, true, Set.of(),
                            BigDecimal.ONE, null),
                    ParamValidator.scalar("side", FieldType.ENUM, false, Set.of("BUY", "SELL"),
                            null, null)),
            Set.of(), List.of());

    private static final CommandCatalog CATALOG = new CommandCatalog(Map.of("cmd.order", ORDER));

    private static ActionParamsService.Request request() {
        return new ActionParamsService.Request(ActionId.parse(ACTION), ACTION, "cmd.order",
                "prices-sim", "prices", List.of("SYM1"));
    }

    private static PluginActionParamsService serviceOver(final Plugin plugin) {
        return new PluginActionParamsService(() -> CATALOG,
                sourceId -> Optional.ofNullable("prices-sim".equals(sourceId) ? plugin : null));
    }

    @Test
    void routesThroughTheTargetCommandsSourceToItsRunningInstance() {
        final RecordingActionPlugin plugin = new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of("symbol", "SYM1", "qty", 100L), Map.of()));

        final ActionParamsService.Answer answer = serviceOver(plugin).resolve(request());

        assertNull(answer.error(), "expected an answer");
        assertEquals(Map.of("symbol", "SYM1", "qty", 100L), answer.defaults());
        // The ACTION id reaches the plugin — it is what the plugin is asked about — but the COMMAND is
        // what selected it. An action's scope is a UI fact and names no plugin.
        assertEquals(ACTION, plugin.seen.actionId());
        assertEquals("prices", plugin.seen.tableRef());
        assertEquals(List.of("SYM1"), plugin.seen.selectionKeys());
    }

    @Test
    void aCommandTheCatalogNoLongerHasIsUnknown() {
        // The index and the catalog compile from the same document, so this is a republish landing
        // between them: transient, and honest to report as such rather than as a plugin fault.
        final ActionParamsService.Answer answer = new PluginActionParamsService(
                () -> CommandCatalog.EMPTY, sourceId -> Optional.of(new RecordingActionPlugin(null)))
                .resolve(request());

        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION", answer.error().code());
    }

    @Test
    void aSourceThatIsNotRunningIsUnavailable() {
        final ActionParamsService.Answer answer =
                new PluginActionParamsService(() -> CATALOG, sourceId -> Optional.empty())
                        .resolve(request());

        assertEquals("ACTION_PARAMS_SOURCE_UNAVAILABLE", answer.error().code());
    }

    @Test
    void aSourceServedByAPlainDataSourceIsNotServiced() {
        // Distinct from ACTION_PARAMS_UNAVAILABLE, which is the whole DEPLOYMENT saying no. Here the
        // deployment services action parameters; this action's plugin does not implement the SPI.
        final ActionParamsService.Answer answer = serviceOver(new DataOnlyPlugin()).resolve(request());

        assertEquals("ACTION_PARAMS_NOT_SERVICED", answer.error().code());
    }

    @Test
    void aPluginsOwnFailureIsPassedThroughWithItsCode() {
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.failed("VENUE_CLOSED", "no venue is open"))).resolve(request());

        assertEquals("VENUE_CLOSED", answer.error().code());
        assertEquals("no venue is open", answer.error().message());
    }

    @Test
    void aPluginFailureWithNoMessageKeepsItsCode() {
        // The record's constructor is public, so a plugin can set a code and no message. The code is
        // what the client acts on; before, the null message failed the encode and the code was lost.
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                new ActionPlugin.ActionParams(Map.of(), Map.of(), "VENUE_CLOSED", null))).resolve(request());

        assertEquals("VENUE_CLOSED", answer.error().code());
        assertEquals(PluginActionParamsService.NO_REASON, answer.error().message());
    }

    @Test
    void aPluginThatAnswersNothingFails() {
        final ActionParamsService.Answer answer =
                serviceOver(new RecordingActionPlugin(null)).resolve(request());

        assertEquals("ACTION_PARAMS_FAILED", answer.error().code());
    }

    // ---- The answer is CHECKED before it is believed ---------------------------------------------

    @Test
    void aDefaultForAParameterTheCommandDoesNotDeclareIsRefused() {
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of("venue", "XLON"), Map.of()))).resolve(request());

        assertEquals("ACTION_PARAMS_INVALID", answer.error().code());
        assertTrue(answer.error().message().contains("venue"), answer.error().message());
    }

    @Test
    void aDefaultThatTheCommandsOwnValidatorRejectsIsRefused() {
        // `qty` has minimum 1. Prefilling 0 puts a value in the form that the very command it is for
        // will reject on submit — a worse failure than saying so now, and one the user would read as
        // their own mistake.
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of("qty", 0L), Map.of()))).resolve(request());

        assertEquals("ACTION_PARAMS_INVALID", answer.error().code());
        assertTrue(answer.error().message().contains("qty"), answer.error().message());
    }

    @Test
    void theSourceComesFromTheREQUESTNotFromWhateverTheCatalogSaysNow() {
        // Routing must not re-resolve the command: the request was admitted against one metadata
        // snapshot, and a republish landing before this runs would point the same action at a
        // different plugin than the one the client is about to invoke. Here the live catalog says
        // `prices-sim` and the request says `other-src`; the request wins, so the resolver is asked
        // about `other-src` and nothing is found there.
        final ActionParamsService.Answer answer = new PluginActionParamsService(() -> CATALOG,
                sourceId -> Optional.ofNullable("prices-sim".equals(sourceId)
                        ? new RecordingActionPlugin(null) : null))
                .resolve(new ActionParamsService.Request(ActionId.parse(ACTION), ACTION, "cmd.order",
                        "other-src", "prices", List.of("SYM1")));

        assertEquals("ACTION_PARAMS_SOURCE_UNAVAILABLE", answer.error().code());
        assertTrue(answer.error().message().contains("other-src"), answer.error().message());
    }

    @Test
    void anOptionTheParameterItselfWouldRejectIsRefused() {
        // Checking the param's NAME and the list's LENGTH cannot see this: every option is a value the
        // user is about to pick, so a list the command would reject is a dropdown whose every choice
        // fails on submit — the same defect as a bad default, one interaction later.
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of(), Map.of("side", List.of("BUY", "HOLD")))))
                .resolve(request());

        assertEquals("ACTION_PARAMS_INVALID", answer.error().code());
        assertTrue(answer.error().message().contains("HOLD"), answer.error().message());
    }

    @Test
    void optionsInsideTheParametersOwnEnumSetAreAllowed() {
        // The ACCEPT direction: a validator applied to options could reject everything and every
        // rejection test would still pass.
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of(), Map.of("side", List.of("BUY", "SELL")))))
                .resolve(request());

        assertNull(answer.error(), "a declared enum value is a legal option");
        assertEquals(List.of("BUY", "SELL"), answer.options().get("side"));
    }

    @Test
    void optionsForAParameterAStringCannotBeAValueOfAreRefused() {
        // `qty` is an int64. An option list is strings on the wire, so offering choices for it is
        // offering values the command cannot take — caught by the same validator, not a second rule.
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of(), Map.of("qty", List.of("100", "200")))))
                .resolve(request());

        assertEquals("ACTION_PARAMS_INVALID", answer.error().code());
    }

    @Test
    void optionsForAParameterTheCommandDoesNotDeclareAreRefused() {
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of(), Map.of("venue", List.of("XLON")))))
                .resolve(request());

        assertEquals("ACTION_PARAMS_INVALID", answer.error().code());
    }

    @Test
    void anUnboundedOptionListIsRefused() {
        final List<String> huge = new ArrayList<>(
                IntStream.range(0, PluginActionParamsService.MAX_OPTIONS_PER_PARAM + 1)
                        .mapToObj(Integer::toString).toList());
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of(), Map.of("symbol", huge)))).resolve(request());

        assertEquals("ACTION_PARAMS_INVALID", answer.error().code());
        assertTrue(answer.error().message().contains("limit"), answer.error().message());
    }

    @Test
    void anOptionListAtTheLimitIsAllowed() {
        // The ACCEPT direction. A cap asserted only by its rejection can be off by one, or zero, and
        // every rejection test still passes.
        final List<String> atLimit = IntStream.range(0, PluginActionParamsService.MAX_OPTIONS_PER_PARAM)
                .mapToObj(Integer::toString).toList();
        final ActionParamsService.Answer answer = serviceOver(new RecordingActionPlugin(
                ActionPlugin.ActionParams.of(Map.of(), Map.of("symbol", atLimit)))).resolve(request());

        assertNull(answer.error(), "the limit is inclusive");
        assertEquals(PluginActionParamsService.MAX_OPTIONS_PER_PARAM,
                answer.options().get("symbol").size());
    }

    /** An {@code ActionPlugin} that records its request and answers whatever the test set. */
    private static final class RecordingActionPlugin extends StubPlugin implements ActionPlugin {
        private final ActionParams answer;
        private ActionParamsRequest seen;

        RecordingActionPlugin(final ActionParams fixedAnswer) {
            this.answer = fixedAnswer;
        }

        @Override
        public PluginDescriptor descriptor() {
            return PluginDescriptor.forActions("test.action", Version.of(1, 0, 0), Version.of(0, 1, 0));
        }

        @Override
        public ActionParams params(final ActionParamsRequest request) {
            seen = request;
            return answer;
        }
    }

    /** Serves data, services no actions — the plugin every deployment already had. */
    private static final class DataOnlyPlugin extends StubPlugin {
        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor("test.data", Version.of(1, 0, 0), Version.of(0, 2, 0),
                    Set.of(Capability.SUBSCRIBE));
        }
    }

    private abstract static class StubPlugin implements Plugin {
        @Override
        public void init(final PluginContext ctx) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public HealthStatus health() {
            return HealthStatus.up();
        }
    }
}
