/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.datasource;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Reusable conformance suite for an {@link ActionPlugin} (ADR-0029 §8, plugin-spi.md §TCK) — the
 * action-SPI counterpart to {@link AbstractDataSourcePluginTck}, which is left alone. A plugin module
 * subclasses this, supplies a fresh plugin and a representative request, and the suite drives
 * lifecycle, descriptor, and the {@code params} contract against the reference
 * {@link VirtualThreadScheduler}/{@link SimplePluginContext}.
 *
 * <p>The properties pinned here are the ones the host RELIES ON and cannot check per call: that
 * {@code params} answers rather than throws, that an answer is either a result or a failure and never
 * an incoherent mixture, and that asking twice asks the same question. A plugin implementing both SPIs
 * runs both suites.
 */
public abstract class AbstractActionPluginTck {

    private ActionPlugin plugin;

    private VirtualThreadScheduler scheduler;

    private PluginContext context;

    /** Creates the suite; a subclass supplies the plugin and its fixtures through the methods below. */
    public AbstractActionPluginTck() {
        // State is created per test in initPlugin().
    }

    /**
     * A fresh, un-initialized plugin instance.
     *
     * @return a new plugin, created before every test; {@code stop} always runs after it, while
     *         {@code init} and {@code start} run only in the cases that need them
     */
    protected abstract ActionPlugin createPlugin();

    /**
     * Config for the source instance under test.
     *
     * @return the config handed to the plugin's {@link PluginContext}; empty by default
     */
    protected Map<String, String> config() {
        return Map.of();
    }

    /**
     * A request the plugin is expected to answer — the id of a real action it services, with whatever
     * table and selection that action would carry.
     *
     * @return the request the {@code params} cases ask with
     */
    protected abstract ActionPlugin.ActionParamsRequest paramsRequest();

    /**
     * A runnable command for the execution suite; return {@code null} (default) to skip it.
     *
     * @return a command the plugin executes, or {@code null} to skip {@code executeMakesExactlyOneTerminalCall}
     */
    protected @Nullable CommandRequest commandRequest() {
        return null;
    }

    @BeforeEach
    void initPlugin() {
        plugin = createPlugin();
        scheduler = new VirtualThreadScheduler();
        context = new SimplePluginContext("tck-source", config(), scheduler);
    }

    @AfterEach
    void stopPlugin() {
        try {
            plugin.stop();
        } finally {
            scheduler.close();
        }
    }

    @Test
    void descriptorDeclaresAnActionSpiVersion() {
        final PluginDescriptor descriptor = plugin.descriptor();
        assertNotNull(descriptor, "descriptor() must not be null");
        assertNotNull(descriptor.actionSpiVersion(),
                "an ActionPlugin must declare actionSpiVersion — discovery gates the jar on it");
        assertTrue(descriptor.servesActions());
        assertFalse(descriptor.pluginId().isBlank(), "pluginId must not be blank");
    }

    @Test
    void lifecycleInitStartStopWithIdempotentStop() {
        plugin.init(context);
        plugin.start();
        final HealthStatus health = plugin.health();
        assertNotNull(health, "health() must not be null while running");
        plugin.stop();
        plugin.stop();   // idempotent: the host may stop a plugin it already stopped
    }

    @Test
    @Timeout(30)
    void paramsAnswersCoherentlyOrFailsExplicitly() {
        plugin.init(context);
        plugin.start();

        final ActionPlugin.ActionParams answer = plugin.params(paramsRequest());

        assertNotNull(answer, "params() must answer; returning null fails the caller's surface");
        assertNotNull(answer.defaults(), "defaults() must not be null");
        assertNotNull(answer.options(), "options() must not be null");
        if (answer.isFailure()) {
            // A failure is a REFUSAL, not a half-answer: the client shows the reason and renders
            // nothing. A payload alongside an error code is two contradictory instructions.
            final String code = answer.errorCode();   // isFailure() is exactly code != null
            assertTrue(code != null && !code.isBlank(), "a failure must carry a non-blank code");
            assertTrue(answer.defaults().isEmpty(), "a failure carries no defaults");
            assertTrue(answer.options().isEmpty(), "a failure carries no options");
        } else {
            assertNotNull(answer.defaults());
            for (final Map.Entry<String, List<String>> entry : answer.options().entrySet()) {
                assertFalse(entry.getKey().isBlank(), "an option list must name a parameter");
                assertNotNull(entry.getValue(), "an option list must not be null (empty is the answer)");
                // `List.of(...).contains(null)` THROWS rather than returning false, so this
                // assertion could only ever have passed by not running — and until #152 no plugin
                // returned an options entry at all, so it never did. A guard that cannot execute
                // looks exactly like one that passes.
                assertFalse(entry.getValue().stream().anyMatch(Objects::isNull),
                        "option values must not be null");
            }
        }
    }

    @Test
    @Timeout(30)
    void paramsIsARepeatableRead() {
        plugin.init(context);
        plugin.start();
        final ActionPlugin.ActionParamsRequest request = paramsRequest();

        final ActionPlugin.ActionParams first = plugin.params(request);
        final ActionPlugin.ActionParams second = plugin.params(request);

        // params() opens a form; the host may retry it, and a client may open the same form twice. If
        // asking changed the answer, a retry would show something the first attempt never could.
        assertEquals(first, second, "params() must not mutate state the next call reads");
    }

    @Test
    @Timeout(30)
    void paramsToleratesAnEmptySelection() {
        plugin.init(context);
        plugin.start();
        final ActionPlugin.ActionParamsRequest request = paramsRequest();

        // A global or panel action carries no selection at all, so every servicer sees this case
        // whether or not its own actions are row-scoped.
        final ActionPlugin.ActionParams answer = plugin.params(new ActionPlugin.ActionParamsRequest(
                request.actionId(), request.tableRef(), List.of()));

        assertNotNull(answer, "an empty selection is a question, not an error");
    }

    @Test
    @Timeout(30)
    void paramsAnswerIsImmutable() {
        plugin.init(context);
        plugin.start();

        final ActionPlugin.ActionParams answer = plugin.params(paramsRequest());

        // The host holds this across a network hop. ActionParams copies on construction, so this
        // catches a plugin that reached around the record — and proves the copy is still there.
        assertThrowsUnsupported(() -> answer.defaults().put("x", "y"));
        assertThrowsUnsupported(() -> answer.options().put("x", List.of()));
    }

    @Test
    @Timeout(30)
    void executeMakesExactlyOneTerminalCall() throws InterruptedException {
        final CommandRequest command = commandRequest();
        assumeTrue(command != null, "no command execution");
        plugin.init(context);
        plugin.start();
        final TckCommandCallback callback = new TckCommandCallback();

        plugin.execute(command, callback);

        assertTrue(callback.awaitTerminal(command.timeout().toMillis() + 2_000, TimeUnit.MILLISECONDS),
                "execute must reach a terminal (result|reject) within its deadline");
        // grace window (latch-based, no sleep) so a late duplicate ack / second terminal is still observed
        assertTrue(callback.awaitNoViolation(200, TimeUnit.MILLISECONDS),
                "no duplicate ack / multiple terminal calls");
        assertEquals(1, callback.terminalCalls(), "exactly one terminal call");
    }

    private static void assertThrowsUnsupported(final Runnable mutation) {
        try {
            mutation.run();
        } catch (final UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError("the answer's collections must be immutable");
    }
}
