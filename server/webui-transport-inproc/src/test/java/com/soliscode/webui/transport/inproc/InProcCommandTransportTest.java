package com.soliscode.webui.transport.inproc;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;
import com.soliscode.webui.transport.spi.CommandServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** In-proc command transport: send routes to the group's handler; replies fan out to reply consumers. */
class InProcCommandTransportTest {

    private final InProcTransport transport = new InProcTransport();

    private static CommandEnvelope envelope(final UUID routeId) {
        return new CommandEnvelope("cancelOrder", "orders", routeId, 7L, "sess-1", FieldMap.empty(), Map.of());
    }

    @Test
    void sendDeliversToTheHandlerAndRepliesToConsumers() throws Exception {
        transport.commandServer("orders", (command, reply) ->
                reply.accept(new CommandReply.Result(command.routeId(),
                        FieldMap.builder().string("status", "ok").build())));
        final List<CommandReply> replies = new CopyOnWriteArrayList<>();
        final CommandClient client = transport.commandClient();
        client.onReply(replies::add);

        final UUID routeId = UUID.randomUUID();
        client.send("orders", envelope(routeId)).toCompletableFuture().get();

        assertEquals(1, replies.size());
        final CommandReply.Result result = assertInstanceOf(CommandReply.Result.class, replies.get(0));
        assertEquals(routeId, result.routeId());
        assertEquals("ok", result.payload().getString("status"));
    }

    @Test
    void sendToAnUnknownGroupFailsTheStage() {
        final CommandClient client = transport.commandClient();
        assertThrows(ExecutionException.class,
                () -> client.send("nope", envelope(UUID.randomUUID())).toCompletableFuture().get());
    }

    @Test
    void onReplyHandleUnregisters() throws Exception {
        transport.commandServer("orders", (command, reply) ->
                reply.accept(new CommandReply.Result(command.routeId(), FieldMap.empty())));
        final List<CommandReply> replies = new CopyOnWriteArrayList<>();
        final CommandClient client = transport.commandClient();
        final AutoCloseable handle = client.onReply(replies::add);

        handle.close();
        client.send("orders", envelope(UUID.randomUUID())).toCompletableFuture().get();
        assertTrue(replies.isEmpty(), "an unregistered reply consumer receives nothing");
    }

    @Test
    void closingTheCommandServerStopsServing() {
        final CommandServer server = transport.commandServer("orders", (command, reply) ->
                reply.accept(new CommandReply.Result(command.routeId(), FieldMap.empty())));
        server.close();
        final CommandClient client = transport.commandClient();
        assertThrows(ExecutionException.class,
                () -> client.send("orders", envelope(UUID.randomUUID())).toCompletableFuture().get());
    }

    @Test
    void rejectReplyCarriesFieldErrors() throws Exception {
        transport.commandServer("orders", (command, reply) ->
                reply.accept(new CommandReply.Reject(command.routeId(), "VALIDATION", "bad",
                        List.of(new CommandReply.CommandFieldError("qty", "required")))));
        final List<CommandReply> replies = new CopyOnWriteArrayList<>();
        final CommandClient client = transport.commandClient();
        client.onReply(replies::add);

        client.send("orders", envelope(UUID.randomUUID())).toCompletableFuture().get();
        final CommandReply.Reject reject = assertInstanceOf(CommandReply.Reject.class, replies.get(0));
        assertEquals("VALIDATION", reject.code());
        assertEquals("qty", reject.fieldErrors().get(0).field());
    }
}
