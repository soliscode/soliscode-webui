package com.soliscode.webui.transport.spi;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A command routed over the bus toward the adapter owning the target source (transport-spi.md;
 * command-router.md §Public interface). The Command Router stamps the server-side {@code routeId}
 * (replies are matched to it) so client correlation values never need to be globally unique.
 *
 * @param commandId    the metadata command id to execute
 * @param sourceId     the data source instance that owns the command
 * @param routeId      server-assigned id used to match the reply on the bus
 * @param correlation  the client's per-session correlation (echoed to the session, not used for routing)
 * @param sessionId    the originating session
 * @param params       the bound, schema-validated parameters
 * @param traceContext W3C trace-propagation headers to carry downstream
 * @param timeout      the deadline the adapter passes to the plugin's {@code execute} (must be positive)
 */
public record CommandEnvelope(String commandId, String sourceId, UUID routeId, long correlation,
        String sessionId, FieldMap params, Map<String, String> traceContext, Duration timeout) {

    public CommandEnvelope {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(routeId, "routeId");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(params, "params");
        Objects.requireNonNull(traceContext, "traceContext");
        Objects.requireNonNull(timeout, "timeout");
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId must not be blank");
        }
        if (sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        traceContext = Map.copyOf(traceContext);
    }
}
