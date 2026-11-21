/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * UI-server-side command transport (transport-spi.md; command-router.md §Public interface). The Command
 * Router sends an envelope toward the owning adapter group and matches replies (by {@code routeId})
 * delivered to registered reply handlers.
 */
public interface CommandClient {

    /**
     * Fire the command toward {@code adapterGroup}; the stage completes when the bus has accepted it for
     * delivery, or completes exceptionally if no owner is reachable (the router maps that to
     * {@code ROUTING_UNAVAILABLE} with no ACK).
     *
     * @param adapterGroup the adapter group that owns the command's source
     * @param command      the routed command, carrying the {@code routeId} its reply is matched to
     * @return a stage completing once the bus has accepted the command for delivery
     */
    CompletionStage<Void> send(String adapterGroup, CommandEnvelope command);

    /**
     * Register a reply handler; close the returned handle to unregister (no global leak on restart).
     *
     * @param handler the consumer every {@link CommandReply} received is delivered to
     * @return the registration handle; close it to unregister {@code handler}
     */
    AutoCloseable onReply(Consumer<CommandReply> handler);
}
