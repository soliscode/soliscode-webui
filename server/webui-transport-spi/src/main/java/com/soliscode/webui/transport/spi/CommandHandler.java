package com.soliscode.webui.transport.spi;

import java.util.function.Consumer;

/**
 * Adapter-side handler for routed commands (transport-spi.md; command-router.md). Registered via
 * {@link Transport#commandServer}; the plugin host implements it by invoking the plugin's
 * {@code execute(cmd, callback)} and emitting exactly one {@link CommandReply} to {@code reply}.
 */
@FunctionalInterface
public interface CommandHandler {

    void handle(CommandEnvelope command, Consumer<CommandReply> reply);
}
