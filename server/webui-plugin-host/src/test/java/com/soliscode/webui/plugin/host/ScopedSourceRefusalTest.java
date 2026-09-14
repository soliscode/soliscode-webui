package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A source whose tables declare params its plugin does not support refuses to start (ADR-0035 §2).
 *
 * <p>The widened {@code subscribe} defaults to delegating to the unscoped form, which is correct
 * exactly where it is honest — for a table declaring no params — and silently wrong for one that
 * does: the plugin would serve the whole table and nobody would be told. That silence is the defect
 * this refusal exists to prevent, and it is the reason the check lives at start rather than at the
 * first subscription.
 */
final class ScopedSourceRefusalTest {

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
        transport.close();
    }

    private DefaultPluginHost hostFor(final PluginDescriptor descriptor) {
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, HealthyTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());
        return host;
    }

    private static PluginDescriptor descriptor(final Set<String> supportedParams) {
        return new PluginDescriptor(HealthyTestPlugin.PLUGIN_ID, Version.of(1, 0, 0),
                Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE), Set.of(), null, supportedParams,
                Set.of());
    }

    private static SourceDefinition source(final List<String> params) {
        final TableSpec table = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(), params);
        return new SourceDefinition("fs", HealthyTestPlugin.PLUGIN_ID, Map.of(), List.of(table));
    }

    @Test
    void refusesATableWhoseParamThePluginDoesNotSupport() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of()));
        final IllegalArgumentException thrown =
                assertThrows(IllegalArgumentException.class, () -> h.startSource(source(List.of("dir"))));
        // Both sides named: the fix is in one of them and an operator cannot know which.
        assertTrue(thrown.getMessage().contains("files"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("dir"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(HealthyTestPlugin.PLUGIN_ID), thrown.getMessage());
    }

    @Test
    void acceptsATableWhoseParamThePluginDeclares() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of("dir")));
        assertDoesNotThrow(() -> h.startSource(source(List.of("dir"))));
    }

    /**
     * A table with no params starts against a plugin that declares none — which is every source that
     * existed before this ADR, and the half of the refusal that proves it is not simply always-on.
     */
    @Test
    void aTableWithNoParamsIsUnaffected() {
        final DefaultPluginHost h = hostFor(descriptor(Set.of()));
        assertDoesNotThrow(() -> h.startSource(source(List.of())));
    }
}
