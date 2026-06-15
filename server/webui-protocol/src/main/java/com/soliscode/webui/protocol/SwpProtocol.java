package com.soliscode.webui.protocol;

/**
 * Protocol identity constants (ADR-0015: negotiated {@code major.minor} in HELLO).
 * Pinned by the shared vector suite; the TS twin lives in {@code @soliscode/protocol}.
 */
public final class SwpProtocol {

    public static final int VERSION_MAJOR = 1;
    // 1.1: additive subscription message group (M1.7, doc 08 §Subscriptions; ADR-0015 minor bump).
    public static final int VERSION_MINOR = 1;
    public static final String VERSION = VERSION_MAJOR + "." + VERSION_MINOR;

    /** WebSocket subprotocol tokens (doc 08, section "Transport and negotiation"). */
    public static final String SUBPROTOCOL_PROTO = "swp.v1.proto";
    public static final String SUBPROTOCOL_JSON = "swp.v1.json";
    public static final String SUBPROTOCOL_PROTO_DATA = "swp.v1.proto.data";

    private SwpProtocol() {
    }
}
