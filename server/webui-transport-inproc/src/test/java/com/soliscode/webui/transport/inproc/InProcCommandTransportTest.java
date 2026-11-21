/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.inproc;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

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

/** In-proc command transport: send dispatches to the group's handler off-thread; replies fan out. */
class InProcCommandTransportTest {

    private final InProcTransport transport = new InProcTransport();

    private static CommandEnvelope envelope(final UUID routeId) {
        return new CommandEnvelope("cancelOrder", "orders", routeId, 7L, "sess-1", FieldMap.empty(),
                Map.of(), Duration.ofSeconds(5), List.of());
    }

    @Test
    void sendDeliversToTheHandlerAndRepliesToConsumers() throws Exception {
        transport.commandServer("orders", (command, reply) ->
                reply.accept(new CommandReply.Result(command.routeId(),
                        FieldMap.builder().string("status", "ok").build())));
        final List<CommandReply> replies = new CopyOnWriteArrayList<>();
        final CountDownLatch replied = new CountDownLatch(1);
        final CommandClient client = transport.commandClient();
        client.onReply(reply -> {
            replies.add(reply);
            replied.countDown();
        });

        final UUID routeId = UUID.randomUUID();
        client.send("orders", envelope(routeId)).toCompletableFuture().get();   // returns at acceptance
        assertTrue(replied.await(5, TimeUnit.SECONDS), "the reply should arrive");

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
        final List<CommandReply> victim = new CopyOnWriteArrayList<>();
        final CountDownLatch active = new CountDownLatch(1);
        final CommandClient client = transport.commandClient();
        final AutoCloseable handle = client.onReply(victim::add);
        handle.close();                               // unregister the victim
        client.onReply(reply -> active.countDown());  // a still-registered consumer paces the assertion

        client.send("orders", envelope(UUID.randomUUID())).toCompletableFuture().get();
        assertTrue(active.await(5, TimeUnit.SECONDS), "the active consumer receives the reply");
        assertTrue(victim.isEmpty(), "an unregistered reply consumer receives nothing");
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
    void registeringADuplicateGroupIsRejected() {
        transport.commandServer("orders", (command, reply) -> { });
        assertThrows(IllegalStateException.class,
                () -> transport.commandServer("orders", (command, reply) -> { }));
    }

    @Test
    void rejectReplyCarriesFieldErrors() throws Exception {
        transport.commandServer("orders", (command, reply) ->
                reply.accept(new CommandReply.Reject(command.routeId(), "VALIDATION", "bad",
                        List.of(new CommandReply.CommandFieldError("qty", "required")))));
        final List<CommandReply> replies = new CopyOnWriteArrayList<>();
        final CountDownLatch replied = new CountDownLatch(1);
        final CommandClient client = transport.commandClient();
        client.onReply(reply -> {
            replies.add(reply);
            replied.countDown();
        });

        client.send("orders", envelope(UUID.randomUUID())).toCompletableFuture().get();
        assertTrue(replied.await(5, TimeUnit.SECONDS), "the reject should arrive");
        final CommandReply.Reject reject = assertInstanceOf(CommandReply.Reject.class, replies.get(0));
        assertEquals("VALIDATION", reject.code());
        assertEquals("qty", reject.fieldErrors().get(0).field());
    }
}
