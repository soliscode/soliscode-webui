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
import com.soliscode.webui.protocol.v1.ClientInfo;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MetadataGet;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.ProtocolVersion;
import com.soliscode.webui.protocol.v1.Resume;
import com.soliscode.webui.protocol.v1.SortDir;
import com.soliscode.webui.protocol.v1.SortKey;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.Viewport;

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

    /** Requests metadata for an app (empty appId ⇒ the HELLO app); etag enables not-modified. */
    void metadataGet(final String appId, final String etag, final long correlation) throws Exception {
        send(new SwpFrame(9, MsgType.MSG_TYPE_METADATA_GET, 0, correlation,
                MetadataGet.newBuilder().setAppId(appId).setEtag(etag).build()));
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
