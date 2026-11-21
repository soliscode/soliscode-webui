/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Command;
import com.soliscode.webui.protocol.generated.v1.CommandReject;
import com.soliscode.webui.protocol.generated.v1.CommandResult;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end SWP command lifecycle: COMMAND frame in → COMMAND_ACK + COMMAND_RESULT / COMMAND_REJECT out. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpCommandIntegrationTest {

    private static final int SUB_ID = 5;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    private static CommandCatalog catalog(final String params) {
        final String json = """
            { "metadataVersion": "1.0", "app": { "id": "it", "version": "1.0.0" },
              "dataSources": [{ "id": "prices-sim", "plugin": "soliscode.market-simulator",
                                "adapterGroup": "monolith" }],
              "commands": [{ "id": "cmd.ping", "source": "prices-sim", "timeoutMs": 2000,
                             "unknownOutcomeGuidance": "x", "params": %s }] }""".formatted(params);
        return CommandCatalog.compile(new AppDefinition("it", "1.0.0", "etag", json));
    }

    private final class Client extends Endpoint {
        private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();

        @Override
        public void onOpen(final Session session, final EndpointConfig config) {
            session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                inbox.add(codec.decodeProto(bytes));
            });
        }
    }

    private Session connect(final Client client) throws Exception {
        final WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        return container.connectToServer(client, ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
    }

    private void send(final Session session, final SwpFrame frame) throws Exception {
        session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
    }

    private SwpFrame await(final Client client, final MsgType type, final int subId, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            final SwpFrame frame = client.inbox.poll(Math.max(1, remaining), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type && frame.subId() == subId) {
                return frame;
            }
        }
        return null;
    }

    private Session handshake(final Client client) throws Exception {
        final Session session = connect(client);
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
        assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");
        return session;
    }

    @Test
    void commandRoundTripsAckThenResult() throws Exception {
        MarketDataBackend.instance().commandService().activate(catalog("[]"));
        final Client client = new Client();
        final Session session = handshake(client);
        try {
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_COMMAND, SUB_ID, 42,
                    Command.newBuilder().setCommandId("cmd.ping").build()));

            assertNotNull(await(client, MsgType.MSG_TYPE_COMMAND_ACK, SUB_ID, 5_000), "no COMMAND_ACK");
            final SwpFrame result = await(client, MsgType.MSG_TYPE_COMMAND_RESULT, SUB_ID, 5_000);
            assertNotNull(result, "no COMMAND_RESULT");
            final CommandResult payload = (CommandResult) result.payload();
            assertEquals("ok", payload.getPayloadOrThrow("status").getStringValue());
            assertEquals(42, result.correlation(), "result carries the correlation");
        } finally {
            session.close();
        }
    }

    @Test
    void invalidParametersAreRejectedWithFieldErrors() throws Exception {
        MarketDataBackend.instance().commandService().activate(catalog(
                "[{ \"id\": \"amount\", \"type\": \"int64\", \"required\": true, \"minimum\": 1 }]"));
        final Client client = new Client();
        final Session session = handshake(client);
        try {
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_COMMAND, SUB_ID, 43,
                    Command.newBuilder().setCommandId("cmd.ping").build()));   // missing required 'amount'

            final SwpFrame rejectFrame = await(client, MsgType.MSG_TYPE_COMMAND_REJECT, SUB_ID, 5_000);
            assertNotNull(rejectFrame, "no COMMAND_REJECT");
            final CommandReject reject = (CommandReject) rejectFrame.payload();
            assertEquals("VALIDATION", reject.getCode());
            assertTrue(reject.getFieldErrorsList().stream().anyMatch(e -> e.getField().equals("amount")),
                    "field error for the missing required param");
        } finally {
            session.close();
        }
    }
}
