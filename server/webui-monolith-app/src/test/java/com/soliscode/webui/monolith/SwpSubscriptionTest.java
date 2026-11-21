/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.Delta;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.Hierarchy;
import com.soliscode.webui.protocol.generated.v1.Locate;
import com.soliscode.webui.protocol.generated.v1.Located;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Range;
import com.soliscode.webui.protocol.generated.v1.Ranged;
import com.soliscode.webui.protocol.generated.v1.Row;
import com.soliscode.webui.protocol.generated.v1.RowRef;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.generated.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.generated.v1.Subscribed;
import com.soliscode.webui.protocol.generated.v1.Unsubscribe;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.ViewportUpdate;
import com.soliscode.webui.view.TreeViewInstance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end M1 slice: subscribe to the simulator-fed table and receive SUBSCRIBED + DELTAs. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSubscriptionTest {

    private static final int SUB_ID = 7;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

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

    /** Polls for the next frame of a given type and subId, or null on timeout. */
    private SwpFrame await(final Client client, final MsgType type, final int subId,
            final long timeoutMs) throws InterruptedException {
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

    @Test
    void subscribeReceivesSchemaThenStreamingDeltas() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0,
                    Subscribe.newBuilder()
                            .setTableRef(MarketDataBackend.TABLE_REF)
                            .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                            .setCadenceMs(100)
                            .build()));

            final SwpFrame subscribed = await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB_ID, 5_000);
            assertNotNull(subscribed, "no SUBSCRIBED");
            assertEquals(5, ((Subscribed) subscribed.payload()).getSchemaCount(), "prices schema");

            // The initial viewport arrives as the first DELTA's upserts (full rows).
            final Row seedRow = awaitUpsertRow(client, 5_000);
            assertNotNull(seedRow, "no DELTA upsert with the seed rows");
            assertTrue(seedRow.containsFields("symbol"), "row carries symbol");
            assertTrue(seedRow.containsFields("price"), "row carries price");
            assertTrue(seedRow.getFieldsOrThrow("price").hasDecimalValue(), "price is a decimal");

            // Ongoing simulator ticks produce further conflated DELTAs.
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, SUB_ID, 5_000), "no streaming DELTA");

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_UNSUBSCRIBE, SUB_ID, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void locateAnswersAPrefixQueryOffTheLoadedViewport() throws Exception {
        // #53 full-table type-ahead: a LOCATE prefix query returns the first matching row's index in the
        // server-sorted order even when it lies OFF the loaded viewport (0-9). Symbols are SIM00000..
        // SIM09999 sorted ASC, so "SIM0001" first matches SIM00010 at index 10.
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            final SwpFrame welcome = await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000);
            assertNotNull(welcome, "no WELCOME");
            // The server advertises the LOCATE capability so a client can enable off-window type-ahead.
            assertTrue(((com.soliscode.webui.protocol.generated.v1.Welcome) welcome.payload()).getCapabilitiesList()
                    .contains("locate"), "WELCOME advertises the locate capability");
            // And DOES advertise `action-params` (ADR-0029 §7/§8, #148 slices 6–7). This assertion was
            // written inverted, with "this inverts when the ActionPlugin SPI binds one" on it: slice 6
            // shipped the frame pair with nothing to service it, and advertising a capability the
            // deployment does not have would stop a client falling back to the values its document
            // declares. Slice 7 binds a real servicer at startup, so the claim is now true.
            assertTrue(((com.soliscode.webui.protocol.generated.v1.Welcome) welcome.payload())
                    .getCapabilitiesList().contains("action-params"),
                    "WELCOME advertises action-params once the deployment binds a servicer");

            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                    .setCadenceMs(100)
                    .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB_ID, 5_000), "no SUBSCRIBED");

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_LOCATE, SUB_ID, 55L, Locate.newBuilder()
                    .setPrefix(Locate.Prefix.newBuilder()
                            .setColumn("symbol").setPrefix("SIM0001").setFromIndex(0).setForward(true))
                    .build()));

            final SwpFrame reply = await(client, MsgType.MSG_TYPE_LOCATED, SUB_ID, 5_000);
            assertNotNull(reply, "no LOCATED");
            assertEquals(55L, reply.correlation(), "LOCATED echoes the request correlation");
            final Located located = (Located) reply.payload();
            assertTrue(located.getFound(), "SIM0001 matches");
            assertEquals(10, located.getIndex(), "first SIM0001* row is at index 10 (off the 0-9 viewport)");
            assertEquals("SIM00010", located.getKey(), "the located row's key");

            // An over-long prefix (> MAX_LOCATE_PREFIX = 256) fails closed — no giant-prefix LOCATE spam.
            send(session, new SwpFrame(4, MsgType.MSG_TYPE_LOCATE, SUB_ID, 56L, Locate.newBuilder()
                    .setPrefix(Locate.Prefix.newBuilder()
                            .setColumn("symbol").setPrefix("S".repeat(257)).setFromIndex(0).setForward(true))
                    .build()));
            final SwpFrame capped = await(client, MsgType.MSG_TYPE_LOCATED, SUB_ID, 5_000);
            assertNotNull(capped, "no LOCATED for the over-long prefix");
            assertFalse(((Located) capped.payload()).getFound(), "an over-long prefix is rejected");

            send(session, new SwpFrame(5, MsgType.MSG_TYPE_UNSUBSCRIBE, SUB_ID, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void rangeAnswersAKeySpanAcrossAnUnloadedAnchor() throws Exception {
        // #53 slice 2: a RANGE query returns the key set of the selection span between two anchors in the
        // server-sorted order, even when an anchor lies OFF the loaded viewport (0-9). Symbols SIM00000..
        // sorted ASC → SIM00005 at index 5 (loaded), SIM00010 at index 10 (off-window); the span [5,10] is
        // the six keys SIM00005..SIM00010.
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            final SwpFrame welcome = await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000);
            assertNotNull(welcome, "no WELCOME");
            assertTrue(((com.soliscode.webui.protocol.generated.v1.Welcome) welcome.payload()).getCapabilitiesList()
                    .contains("range"), "WELCOME advertises the range capability");

            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                    .setCadenceMs(100)
                    .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB_ID, 5_000), "no SUBSCRIBED");

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_RANGE, SUB_ID, 77L, Range.newBuilder()
                    .setAnchorKey("SIM00010").setTargetKey("SIM00005").build()));
            final SwpFrame reply = await(client, MsgType.MSG_TYPE_RANGED, SUB_ID, 5_000);
            assertNotNull(reply, "no RANGED");
            assertEquals(77L, reply.correlation(), "RANGED echoes the request correlation");
            final Ranged ranged = (Ranged) reply.payload();
            assertTrue(ranged.getResolved(), "both anchors resolve");
            assertFalse(ranged.getTruncated(), "a 6-row span is well within the cap");
            assertEquals(6, ranged.getSpanCount(), "SIM00005..SIM00010 inclusive");
            assertEquals(List.of("SIM00005", "SIM00006", "SIM00007", "SIM00008", "SIM00009", "SIM00010"),
                    ranged.getKeysList(), "the span keys in sorted order, spanning the 0-9 viewport edge");

            // An anchor no longer in the view fails closed → resolved=false (client single-selects the target).
            send(session, new SwpFrame(4, MsgType.MSG_TYPE_RANGE, SUB_ID, 78L, Range.newBuilder()
                    .setAnchorKey("NOPE").setTargetKey("SIM00005").build()));
            final SwpFrame unresolved = await(client, MsgType.MSG_TYPE_RANGED, SUB_ID, 5_000);
            assertNotNull(unresolved, "no RANGED for the missing anchor");
            assertFalse(((Ranged) unresolved.payload()).getResolved(), "a missing anchor is unresolved");

            send(session, new SwpFrame(5, MsgType.MSG_TYPE_UNSUBSCRIBE, SUB_ID, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void locateFailsClosedOnANonStringSortColumn() throws Exception {
        // #53: LOCATE is answerable only for a column DECLARED string. A non-string primary sort column
        // (here the DECIMAL `price`; the same gate covers ENUM, which carries as a Java String but is not a
        // type-ahead column) yields found=false so the client keeps its loaded-window scan.
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .addSort(SortKey.newBuilder().setColumn("price").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                    .setCadenceMs(100)
                    .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB_ID, 5_000), "no SUBSCRIBED");

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_LOCATE, SUB_ID, 77L, Locate.newBuilder()
                    .setPrefix(Locate.Prefix.newBuilder()
                            .setColumn("price").setPrefix("1").setFromIndex(0).setForward(true))
                    .build()));

            final SwpFrame reply = await(client, MsgType.MSG_TYPE_LOCATED, SUB_ID, 5_000);
            assertNotNull(reply, "no LOCATED");
            assertEquals(77L, reply.correlation(), "LOCATED echoes the request correlation");
            final Located located = (Located) reply.payload();
            assertFalse(located.getFound(), "a non-string declared sort column is not locatable");
            assertEquals(0, located.getIndex(), "not-found zeroes the index");
            assertEquals("", located.getKey(), "not-found zeroes the key");

            send(session, new SwpFrame(4, MsgType.MSG_TYPE_UNSUBSCRIBE, SUB_ID, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void rejectsUnknownTableAndHandlesViewportSortAndUnsubscribe() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            // Unknown table is rejected.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 8, 0,
                    Subscribe.newBuilder().setTableRef("does-not-exist").build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 8, 5_000);
            assertNotNull(reject, "no SUBSCRIBE_REJECT");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNKNOWN_TABLE,
                    ((SubscribeReject) reject.payload()).getCode());

            // A valid subscription, then scroll the viewport, re-sort, and unsubscribe.
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE, 9, 0,
                    Subscribe.newBuilder()
                            .setTableRef(MarketDataBackend.TABLE_REF)
                            .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(4))
                            .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 9, 5_000), "no SUBSCRIBED");
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, 9, 5_000), "no initial DELTA");

            send(session, new SwpFrame(4, MsgType.MSG_TYPE_VIEWPORT, 9, 0, ViewportUpdate.newBuilder()
                    .setViewport(Viewport.newBuilder().setFirst(5).setLast(9)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, 9, 5_000), "no DELTA after scroll");

            send(session, new SwpFrame(5, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, 9, 0,
                    SubscribeUpdate.newBuilder()
                            .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_DESC))
                            .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, 9, 5_000), "no DELTA after re-sort");

            send(session, new SwpFrame(6, MsgType.MSG_TYPE_UNSUBSCRIBE, 9, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void treeSubscriptionFlattensExpandsAndRejectsBadParentKey() throws Exception {
        final int treeSub = 12;
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            // A hierarchy descriptor naming a column that isn't on the table is rejected as INVALID_HIERARCHY.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 11, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TREE_TABLE_REF)
                    .setHierarchy(Hierarchy.newBuilder().setParentKey("not-a-column"))
                    .build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 11, 5_000);
            assertNotNull(reject, "no SUBSCRIBE_REJECT for bad parent_key");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_HIERARCHY,
                    ((SubscribeReject) reject.payload()).getCode());

            // A tree subscription: flatten the static 'tree' fixture over its 'parent' relation, id ASC.
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE, treeSub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TREE_TABLE_REF)
                    .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(49))
                    .setHierarchy(Hierarchy.newBuilder().setParentKey(MarketDataBackend.TREE_PARENT_COLUMN))
                    .build()));
            final SwpFrame subscribed = await(client, MsgType.MSG_TYPE_SUBSCRIBED, treeSub, 5_000);
            assertNotNull(subscribed, "no SUBSCRIBED for tree");
            assertEquals(3, ((Subscribed) subscribed.payload()).getSchemaCount(), "tree schema id/parent/label");

            // Collapsed: only the two roots are visible, in pre-order (id ASC: a@0, b@1); the subtree is
            // excluded from BOTH the window and the total.
            final Delta seed = awaitUpsertDelta(client, treeSub, 5_000);
            assertNotNull(seed, "no seed DELTA");
            assertEquals(Set.of("a", "b"), upsertKeys(seed), "collapsed → roots only");
            assertEquals(2, seed.getTotalRows(), "collapsed total excludes the subtree");
            assertEquals(0, index(seed, "a"), "root a is first");
            assertEquals(1, index(seed, "b"), "root b is second");
            assertEquals(0, depth(seed, "a"), "root depth");
            assertTrue(hasChildren(seed, "a"), "root a is expandable");
            assertEquals(0, depth(seed, "b"), "root depth");
            assertFalse(hasChildren(seed, "b"), "leaf root b is not expandable");

            // Expand a: its children enter pre-order right after it (a@0, a-1@1, a-2@2), depth 1.
            send(session, new SwpFrame(4, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, treeSub, 0,
                    SubscribeUpdate.newBuilder()
                            .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_ASC))
                            .addHierarchyExpand("a")
                            .build()));
            final Delta expandA = awaitUpsertDelta(client, treeSub, 5_000);
            assertNotNull(expandA, "no DELTA after expand a");
            assertTrue(upsertKeys(expandA).containsAll(Set.of("a-1", "a-2")), "a's children entered");
            assertEquals(4, expandA.getTotalRows(), "total now counts the revealed children");
            assertEquals(1, index(expandA, "a-1"), "first child directly under its parent");
            assertEquals(2, index(expandA, "a-2"), "second child in sibling order");
            assertEquals(1, depth(expandA, "a-1"), "child depth");
            assertTrue(hasChildren(expandA, "a-1"), "a-1 has its own child");
            assertEquals(1, depth(expandA, "a-2"), "child depth");
            assertFalse(hasChildren(expandA, "a-2"), "a-2 is a leaf");

            // Expand a AND a-1: the grandchild enters at depth 2, index 2 (between a-1@1 and a-2@3).
            send(session, new SwpFrame(5, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, treeSub, 0,
                    SubscribeUpdate.newBuilder()
                            .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_ASC))
                            .addHierarchyExpand("a").addHierarchyExpand("a-1")
                            .build()));
            final Delta expandA1 = awaitUpsertDelta(client, treeSub, 5_000);
            assertNotNull(expandA1, "no DELTA after expand a-1");
            assertTrue(upsertKeys(expandA1).contains("a-1-x"), "grandchild entered");
            assertEquals(5, expandA1.getTotalRows(), "total counts the grandchild");
            assertEquals(2, index(expandA1, "a-1-x"), "grandchild sits directly under a-1");
            assertEquals(2, depth(expandA1, "a-1-x"), "grandchild depth");

            // A re-SUBSCRIBE on the LIVE sub with a bad parent_key rejects WITHOUT tearing the sub down
            // (validation precedes teardown) — proven by the collapse below still driving the same view.
            send(session, new SwpFrame(6, MsgType.MSG_TYPE_SUBSCRIBE, treeSub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TREE_TABLE_REF)
                    .setHierarchy(Hierarchy.newBuilder().setParentKey("not-a-column"))
                    .build()));
            final SwpFrame liveReject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, treeSub, 5_000);
            assertNotNull(liveReject, "no reject for bad re-subscribe");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_HIERARCHY,
                    ((SubscribeReject) liveReject.payload()).getCode());

            // Collapse (full-state SUBSCRIBE_UPDATE with an empty expand set, NOT additive): the whole
            // subtree leaves and the total returns to the two roots — and the still-live view answers it.
            send(session, new SwpFrame(7, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, treeSub, 0,
                    SubscribeUpdate.newBuilder()
                            .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_ASC))
                            .build()));
            final Delta collapse = awaitDeleteDelta(client, treeSub, 5_000);
            assertNotNull(collapse, "no DELTA after collapse");
            assertTrue(deleteKeys(collapse).containsAll(Set.of("a-1", "a-2", "a-1-x")), "subtree left");
            assertEquals(2, collapse.getTotalRows(), "collapse restores the root-only total");

            send(session, new SwpFrame(8, MsgType.MSG_TYPE_UNSUBSCRIBE, treeSub, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void blotterIsSubscribableAsAnOrderExecutionHierarchy() throws Exception {
        final int badSub = 20;
        final int blotterSub = 21;
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            // The command-fed blotter is a registered subscribable table (not metadata-declared): a bad
            // parent_key is rejected as INVALID_HIERARCHY, proving parent_key validates against its schema.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, badSub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.BLOTTER_TABLE_REF)
                    .setHierarchy(Hierarchy.newBuilder().setParentKey("not-a-column"))
                    .build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, badSub, 5_000);
            assertNotNull(reject, "no reject for bad blotter parent_key");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_HIERARCHY,
                    ((SubscribeReject) reject.payload()).getCode());

            // It subscribes as an order→execution hierarchy over its self-referential parent, announcing
            // the unified 10-column order+execution schema.
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE, blotterSub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.BLOTTER_TABLE_REF)
                    .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(49))
                    .setHierarchy(Hierarchy.newBuilder().setParentKey(MarketDataBackend.BLOTTER_PARENT_COLUMN))
                    .build()));
            final SwpFrame subscribed = await(client, MsgType.MSG_TYPE_SUBSCRIBED, blotterSub, 5_000);
            assertNotNull(subscribed, "no SUBSCRIBED for blotter");
            final Set<String> cols = Set.copyOf(((Subscribed) subscribed.payload()).getSchemaList().stream()
                    .map(ColumnSchema::getId).toList());
            assertEquals(Set.of("id", "parent", "kind", "symbol", "side", "qty", "price", "filledQty",
                    "status", "time"), cols, "blotter announces the unified order+execution columns");

            send(session, new SwpFrame(4, MsgType.MSG_TYPE_UNSUBSCRIBE, blotterSub, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void userFilterNarrowsMembershipAndUpdateReplacesIt() throws Exception {
        final int sub = 13;
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            // A structured user filter (tables.md T8): symbol == SIM00001 → exactly that one row.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, sub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .setFilter("{\"all\":[{\"col\":\"symbol\",\"op\":\"eq\",\"values\":[\"SIM00001\"]}]}")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(49))
                    .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, sub, 5_000), "no SUBSCRIBED");
            final Delta seed = awaitUpsertDelta(client, sub, 5_000);
            assertNotNull(seed, "no seed DELTA");
            assertEquals(Set.of("SIM00001"), upsertKeys(seed), "filter admits only the matching row");
            assertEquals(1, seed.getTotalRows(), "filtered total");

            // A full-state SUBSCRIBE_UPDATE with a different filter replaces membership (SIM00002).
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, sub, 0, SubscribeUpdate.newBuilder()
                    .setFilter("{\"all\":[{\"col\":\"symbol\",\"op\":\"eq\",\"values\":[\"SIM00002\"]}]}")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .build()));
            final Delta updated = awaitUpsertDelta(client, sub, 5_000);
            assertNotNull(updated, "no DELTA after filter update");
            assertTrue(upsertKeys(updated).contains("SIM00002"), "new filter admits SIM00002");
            assertEquals(1, updated.getTotalRows(), "filtered total after update");

            send(session, new SwpFrame(4, MsgType.MSG_TYPE_UNSUBSCRIBE, sub, 0, Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void invalidFilterIsRejectedWithInvalidFilterCode() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            // Unknown column → INVALID_FILTER.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 14, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .setFilter("{\"all\":[{\"col\":\"nope\",\"op\":\"eq\",\"values\":[\"x\"]}]}")
                    .build()));
            final SwpFrame badColumn = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 14, 5_000);
            assertNotNull(badColumn, "no reject for unknown filter column");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER,
                    ((SubscribeReject) badColumn.payload()).getCode());

            // Malformed filter JSON → INVALID_FILTER.
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE, 15, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF).setFilter("not json{").build()));
            final SwpFrame badJson = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 15, 5_000);
            assertNotNull(badJson, "no reject for malformed filter JSON");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER,
                    ((SubscribeReject) badJson.payload()).getCode());

            // A filter combined with a hierarchy view is rejected (tree+filter is out for the MVP).
            send(session, new SwpFrame(4, MsgType.MSG_TYPE_SUBSCRIBE, 16, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TREE_TABLE_REF)
                    .setHierarchy(Hierarchy.newBuilder().setParentKey(MarketDataBackend.TREE_PARENT_COLUMN))
                    .setFilter("{\"all\":[{\"col\":\"label\",\"op\":\"contains\",\"values\":[\"x\"]}]}")
                    .build()));
            final SwpFrame treeFilter = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 16, 5_000);
            assertNotNull(treeFilter, "no reject for tree+filter");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER,
                    ((SubscribeReject) treeFilter.payload()).getCode());
        } finally {
            session.close();
        }
    }

    /** A TREE view takes no filter, on an update as at SUBSCRIBE: the update is refused. */
    @Test
    void aFilterUpdateOnATreeViewIsRejected() throws Exception {
        final int sub = 18;
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, sub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TREE_TABLE_REF)
                    .setHierarchy(Hierarchy.newBuilder().setParentKey(MarketDataBackend.TREE_PARENT_COLUMN))
                    .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, sub, 5_000), "no SUBSCRIBED");

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, sub, 0, SubscribeUpdate.newBuilder()
                    .setFilter("{\"all\":[{\"col\":\"label\",\"op\":\"contains\",\"values\":[\"x\"]}]}")
                    .build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, sub, 5_000);
            assertNotNull(reject, "no reject for a filter update on a tree");
            final SubscribeReject payload = (SubscribeReject) reject.payload();
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER, payload.getCode());
            assertEquals("invalid filter: filter is not supported on this view", payload.getMessage());
        } finally {
            session.close();
        }
    }

    @Test
    void badFilterUpdateRejectsButKeepsTheSubscriptionLive() throws Exception {
        final int sub = 17;
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, sub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .setFilter("{\"all\":[{\"col\":\"symbol\",\"op\":\"eq\",\"values\":[\"SIM00001\"]}]}")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(49))
                    .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, sub, 5_000), "no SUBSCRIBED");
            assertEquals(Set.of("SIM00001"), upsertKeys(awaitUpsertDelta(client, sub, 5_000)), "seed");

            // A bad UPDATE filter (unknown column) is rejected — but the subscription stays live.
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, sub, 0, SubscribeUpdate.newBuilder()
                    .setFilter("{\"all\":[{\"col\":\"nope\",\"op\":\"eq\",\"values\":[\"x\"]}]}")
                    .build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, sub, 5_000);
            assertNotNull(reject, "no reject for bad update filter");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER,
                    ((SubscribeReject) reject.payload()).getCode());

            // The still-live view answers a subsequent VALID update (proves it wasn't torn down).
            send(session, new SwpFrame(4, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, sub, 0, SubscribeUpdate.newBuilder()
                    .setFilter("{\"all\":[{\"col\":\"symbol\",\"op\":\"eq\",\"values\":[\"SIM00002\"]}]}")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .build()));
            assertTrue(upsertKeys(awaitUpsertDelta(client, sub, 5_000)).contains("SIM00002"),
                    "the live view applied the later valid filter");

            send(session, new SwpFrame(5, MsgType.MSG_TYPE_UNSUBSCRIBE, sub, 0, Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void searchOrGroupAdmitsRowsMatchingAnyClause() throws Exception {
        final int sub = 18;
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            // An OR group (tables.md T9 full-text search shape): symbol == SIM00001 OR symbol == SIM00002.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, sub, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .setFilter("{\"all\":[],\"any\":[{\"col\":\"symbol\",\"op\":\"eq\",\"values\":[\"SIM00001\"]},"
                            + "{\"col\":\"symbol\",\"op\":\"eq\",\"values\":[\"SIM00002\"]}]}")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(49))
                    .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, sub, 5_000), "no SUBSCRIBED");
            final Delta seed = awaitUpsertDelta(client, sub, 5_000);
            assertNotNull(seed, "no seed DELTA");
            assertEquals(Set.of("SIM00001", "SIM00002"), upsertKeys(seed), "OR admits either match");
            assertEquals(2, seed.getTotalRows(), "OR total");

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_UNSUBSCRIBE, sub, 0, Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    /** Awaits the first DELTA for {@code subId} that carries at least one upsert. */
    private Delta awaitUpsertDelta(final Client client, final int subId, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_DELTA, subId,
                    (deadline - System.nanoTime()) / 1_000_000L);
            if (frame != null && ((Delta) frame.payload()).getUpsertsCount() > 0) {
                return (Delta) frame.payload();
            }
        }
        return null;
    }

    /** Awaits the first DELTA for {@code subId} that carries at least one delete (e.g. a collapse). */
    private Delta awaitDeleteDelta(final Client client, final int subId, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_DELTA, subId,
                    (deadline - System.nanoTime()) / 1_000_000L);
            if (frame != null && ((Delta) frame.payload()).getDeletesCount() > 0) {
                return (Delta) frame.payload();
            }
        }
        return null;
    }

    private static Set<String> upsertKeys(final Delta delta) {
        final Set<String> keys = new HashSet<>();
        for (final Row row : delta.getUpsertsList()) {
            keys.add(row.getKey());
        }
        return keys;
    }

    private static Set<String> deleteKeys(final Delta delta) {
        final Set<String> keys = new HashSet<>();
        for (final RowRef ref : delta.getDeletesList()) {
            keys.add(ref.getKey());
        }
        return keys;
    }

    /** The pre-order rank (server-sorted index) of the upsert for {@code key}. */
    private static int index(final Delta delta, final String key) {
        return upsert(delta, key).getIndex();
    }

    /** The synthetic tree depth on the upsert for {@code key} (view-engine.md §Tree views). */
    private static long depth(final Delta delta, final String key) {
        return upsert(delta, key).getFieldsOrThrow(TreeViewInstance.DEPTH_FIELD).getInt64Value();
    }

    private static boolean hasChildren(final Delta delta, final String key) {
        return upsert(delta, key).getFieldsOrThrow(TreeViewInstance.HAS_CHILDREN_FIELD).getBoolValue();
    }

    private static Row upsert(final Delta delta, final String key) {
        for (final Row row : delta.getUpsertsList()) {
            if (row.getKey().equals(key)) {
                return row;
            }
        }
        throw new AssertionError("no upsert for key " + key + " in " + upsertKeys(delta));
    }

    /** Awaits the first DELTA carrying at least one upsert and returns that row. */
    private Row awaitUpsertRow(final Client client, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_DELTA, SUB_ID,
                    (deadline - System.nanoTime()) / 1_000_000L);
            if (frame != null && ((Delta) frame.payload()).getUpsertsCount() > 0) {
                return ((Delta) frame.payload()).getUpserts(0);
            }
        }
        return null;
    }
}
