/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Bye;
import com.soliscode.webui.protocol.generated.v1.ClientInfo;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MetadataGet;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.WsDelete;
import com.soliscode.webui.protocol.generated.v1.WsGet;
import com.soliscode.webui.protocol.generated.v1.WsList;
import com.soliscode.webui.protocol.generated.v1.WsPut;

/**
 * Minimal SWP WebSocket client for the resume integration tests: decodes inbound frames, tracks the
 * highest seq seen per stream (the resume ack), and offers HELLO/SUBSCRIBE helpers.
 */
final class ResumeTestClient extends Endpoint {

    final CountDownLatch closed = new CountDownLatch(1);
    volatile int closeCode = -1;
    private final SwpCodec codec = new SwpCodec();
    private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
    private final Map<Integer, Long> maxSeqBySub = new ConcurrentHashMap<>();
    private Session session;

    static ResumeTestClient connect(final int port) throws Exception {
        final ResumeTestClient client = new ResumeTestClient();
        client.session = ContainerProvider.getWebSocketContainer().connectToServer(
                client, ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
        return client;
    }

    @Override
    public void onOpen(final Session newSession, final EndpointConfig config) {
        // Accept large binary frames: a full Application Definition can exceed the container's ~8 KB default
        // buffer (a real browser handles it), so raise the cap or an oversized METADATA frame is dropped.
        newSession.setMaxBinaryMessageBufferSize(1_048_576);
        newSession.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
            final byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            final SwpFrame frame = codec.decodeProto(bytes);
            maxSeqBySub.merge(frame.subId(), frame.seq(), Math::max);
            inbox.add(frame);
        });
    }

    @Override
    public void onClose(final Session src, final CloseReason reason) {
        closeCode = reason.getCloseCode().getCode();
        closed.countDown();
    }

    long maxSeq(final int subId) {
        return maxSeqBySub.getOrDefault(subId, 0L);
    }

    void send(final SwpFrame frame) throws Exception {
        session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
    }

    void close() throws Exception {
        session.close();
    }

    /** Sends HELLO with the dev token; pass a non-null {@code resume} to rejoin a session. */
    void hello(final Resume resume) throws Exception {
        hello("dev", resume);
    }

    /** Sends HELLO with an explicit access token (for RBAC/auth tests). */
    void hello(final String token, final Resume resume) throws Exception {
        final Hello.Builder hello = Hello.newBuilder().setToken(token)
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(3))
                .setClient(ClientInfo.newBuilder().setApp("dev-harness").setVer("test"));
        if (resume != null) {
            hello.setResume(resume);
        }
        send(SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, hello.build()));
    }

    /** Sends a graceful BYE with a reason; the server audits the session end with it (#84). */
    void bye(final String reason) throws Exception {
        send(SwpFrame.of(2, MsgType.MSG_TYPE_BYE, Bye.newBuilder().setReason(reason).build()));
    }

    /** Requests metadata for an app (empty appId ⇒ the HELLO app); etag enables not-modified. */
    void metadataGet(final String appId, final String etag, final long correlation) throws Exception {
        send(new SwpFrame(9, MsgType.MSG_TYPE_METADATA_GET, 0, correlation,
                MetadataGet.newBuilder().setAppId(appId).setEtag(etag).build()));
    }

    /** Owner-scoped resource CRUD (WS_*). Replies arrive as WS_RESULT, matched by correlation. */
    void wsPut(final String id, final String name, final String document, final long correlation)
            throws Exception {
        wsPut("workspace", id, name, document, correlation);
    }

    void wsGet(final String id, final long correlation) throws Exception {
        wsGet("workspace", id, correlation);
    }

    void wsList(final long correlation) throws Exception {
        wsList("workspace", correlation);
    }

    void wsDelete(final String id, final long correlation) throws Exception {
        wsDelete("workspace", id, correlation);
    }

    /** Resource-parameterized WS_* (e.g. {@code "theme"}); the no-resource overloads default to workspace. */
    void wsPut(final String resource, final String id, final String name, final String document,
            final long correlation) throws Exception {
        send(new SwpFrame(10, MsgType.MSG_TYPE_WS_PUT, 0, correlation, WsPut.newBuilder()
                .setResource(resource).setId(id).setName(name).setDocument(document).build()));
    }

    void wsGet(final String resource, final String id, final long correlation) throws Exception {
        send(new SwpFrame(11, MsgType.MSG_TYPE_WS_GET, 0, correlation,
                WsGet.newBuilder().setResource(resource).setId(id).build()));
    }

    void wsList(final String resource, final long correlation) throws Exception {
        send(new SwpFrame(12, MsgType.MSG_TYPE_WS_LIST, 0, correlation,
                WsList.newBuilder().setResource(resource).build()));
    }

    void wsDelete(final String resource, final String id, final long correlation) throws Exception {
        send(new SwpFrame(13, MsgType.MSG_TYPE_WS_DELETE, 0, correlation,
                WsDelete.newBuilder().setResource(resource).setId(id).build()));
    }

    void subscribe(final int subId) throws Exception {
        send(new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0, Subscribe.newBuilder()
                .setTableRef(MarketDataBackend.TABLE_REF)
                .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                .setCadenceMs(100)
                .build()));
    }

    /** Polls for the next frame of a given type (any subId), or null on timeout. */
    SwpFrame await(final MsgType type, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = inbox.poll(
                    Math.max(1, (deadline - System.nanoTime()) / 1_000_000L), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type) {
                return frame;
            }
        }
        return null;
    }
}
