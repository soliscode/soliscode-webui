/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Session;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.SwpProtocol;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A HELLO reaching an endpoint that holds no services (M8.330, NullAway on monolith-app).
 *
 * <p>The endpoint keeps its required services only when {@code onOpen} found all of them; otherwise
 * it refuses the socket and holds none. A HELLO that still arrives must be refused again, not
 * authenticated against a null service: before, it threw an NPE out of {@code onMessage}.
 *
 * <p>Driven without {@code onOpen}: whether the services' static instances are registered depends on
 * which Spring contexts other tests in this JVM have started, so a test cannot make {@code onOpen}
 * find them missing. Without it the endpoint is in the same state a refused open leaves.
 */
class SwpEndpointServicesTest {

    @Test
    void aHelloWithNoServicesIsRefusedAsServiceUnavailable() {
        final List<CloseReason> closes = new ArrayList<>();
        final Session socket = (Session) Proxy.newProxyInstance(Session.class.getClassLoader(),
                new Class<?>[] {Session.class}, (self, method, args) -> {
                    if ("close".equals(method.getName()) && args != null && args.length == 1) {
                        closes.add((CloseReason) args[0]);
                        return null;
                    }
                    if (method.getDeclaringClass() == Object.class) {
                        return "equals".equals(method.getName()) ? self == args[0]
                                : "hashCode".equals(method.getName()) ? System.identityHashCode(self)
                                : "Session@stub";
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        final byte[] hello = new SwpCodec().encodeProto(SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                Hello.newBuilder().setToken("dev")
                        .setProto(ProtocolVersion.newBuilder().setMajor(SwpProtocol.VERSION_MAJOR)).build()));

        new SwpEndpoint().onMessage(hello, socket);

        assertEquals(1, closes.size(), "one close, the refusal");
        assertEquals(4400, closes.get(0).getCloseCode().getCode());
        assertEquals("service unavailable", closes.get(0).getReasonPhrase());
    }
}
