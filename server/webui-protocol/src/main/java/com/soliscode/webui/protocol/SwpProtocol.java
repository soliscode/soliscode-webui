package com.soliscode.webui.protocol;

/**
 * Protocol identity constants (ADR-0015: negotiated {@code major.minor} in HELLO).
 * Pinned by the shared vector suite; the TS twin lives in {@code @soliscode/protocol}.
 */
public final class SwpProtocol {

    public static final int VERSION_MAJOR = 1;
    // 1.1: subscription message group (M1.7). 1.2: TOKEN_REFRESH/BYE + auth error codes (M2.9).
    // 1.3: HELLO.resume + RESUMED (M2.10 session resume). All additive (ADR-0015 minor bumps).
    public static final int VERSION_MINOR = 3;
    public static final String VERSION = VERSION_MAJOR + "." + VERSION_MINOR;

    /** WebSocket subprotocol tokens (doc 08, section "Transport and negotiation"). */
    public static final String SUBPROTOCOL_PROTO = "swp.v1.proto";
    public static final String SUBPROTOCOL_JSON = "swp.v1.json";
    public static final String SUBPROTOCOL_PROTO_DATA = "swp.v1.proto.data";

    private SwpProtocol() {
    }
}
