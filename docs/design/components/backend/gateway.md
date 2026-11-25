# Connection Gateway

## Module

`webui-gateway` (depends on `webui-protocol`, `webui-session`, `webui-security`, `webui-common`).

## Responsibility

Terminates the client WebSocket, negotiates SWP subprotocol/encoding and compression, performs
handshake authentication (an opt-in Origin check at upgrade, `webui.swp.allowed-origins`, and
token validation on `HELLO`), decodes inbound
frames and dispatches them to the owning components, and owns the per-connection outbound writer
with strict-priority lanes. It is the only component that touches raw sockets; everything above
it deals in decoded `Frame`s ([08-protocol](../../system/08-protocol.md)).

## Public interface

```java
// Jakarta WebSocket endpoint, registered programmatically (no Spring magic in the library module)
public final class SwpEndpoint extends jakarta.websocket.Endpoint {
  @Override public void onOpen(Session ws, EndpointConfig cfg);   // attaches a ConnectionActor
  @Override public void onClose(Session ws, CloseReason reason);
  @Override public void onError(Session ws, Throwable t);
}

public interface FrameDispatcher {                 // implemented by webui-session
  void onFrame(ConnectionHandle conn, Frame frame); // decoded, pre-auth only HELLO allowed
}

public interface ConnectionHandle {                // given to Session/Conflation for output
  void enqueue(Lane lane, EncodedFrame frame);     // bounded; returns via LaneAdmission policy
  LaneStats stats();                               // queue depths, bufferedAmount estimate
  void close(int code, String reason);
}

enum Lane { COMMAND, CONTROL, SNAPSHOT, DATA }     // strict priority, this order (D1)
```

## Internal design

**Upgrade and negotiation.** When `webui.swp.allowed-origins` is set, a servlet filter on `/swp`
checks the `Origin` header against it before Tomcat's `WsFilter` sees the request (reject 403
pre-upgrade; defense in depth per doc 09 §Browser-side considerations, where the rules are; auth is
token-based, not cookie-based). Unset, the default, any origin may upgrade. Subprotocol selection:
server picks `swp.v1.proto` if offered, else `swp.v1.json`; the auxiliary socket variant
`swp.v1.proto.data` (doc 08) is accepted only when the server policy enables it and the `HELLO`
carries a valid existing session token. The selected subprotocol fixes the codec for the connection
lifetime.

**Handshake auth.** The connection starts in `PENDING_HELLO` with a short deadline (default 5 s).
Only `HELLO` is dispatched in this state; anything else closes `4400`. Token validation runs on a
virtual thread via `webui-security`: signature against the cached JWKS (refresh on unknown `kid`,
rate-limited), `iss`, `aud`, `exp`, required claims. Tokens travel in the `HELLO` payload, never
in the URL. Failure closes `4401` without detail beyond a generic code (no oracle). Success hands
the connection to the Session Manager, which replies `WELCOME`.

**Inbound path.** `onMessage(byte[])` decodes the `Frame` envelope (cheap: tag/varint scan), does
size and basic sanity checks, and dispatches by `MsgType` group: session control → Session
Manager; `SUBSCRIBE*`/`VIEWPORT`/`QUERY*` → Subscription Manager; `COMMAND` → Command Router;
`ACTION_LOG`/`CLIENT_METRICS` → audit/telemetry intake. Payload decode is deferred to the target
component (it knows the schema), keeping the gateway codec-thin. Decode errors produce
`ERROR{MALFORMED}` and an error counter; repeated errors close `4400`.
**Implemented** (#267) in `SwpEndpoint.onMalformed`. The counter is per SOCKET, deliberately: a resume
costs an authenticated handshake, so a fresh count per socket bounds the cost at one log line per
handshake. The first two malformed frames after the handshake are answered `ERROR{MALFORMED}`
(correlation 0, so the client routes it to no request), and the third (`MALFORMED_FRAME_LIMIT`) closes
`4400`, which the client treats like any drop: reconnect and resume. One INFO line per socket, the
close's; no stack trace. An envelope of an UNKNOWN type is not malformed: it is answered
`ERROR{UNSUPPORTED_TYPE}` with its correlation and not counted (doc 08 §Versioning). Before the
handshake any non-`HELLO` closes (doc 09 §Logs before authentication).

**Per-connection writer.** One virtual thread per connection parks on a multi-lane structure:
four bounded ArrayDeque-backed queues guarded by a single lock + condition (contention is
two-party only: enqueuer and writer). Drain is strict priority — COMMAND fully, then CONTROL,
then SNAPSHOT, then DATA — re-checking higher lanes after every frame, so a queued ack waits at
most one in-flight frame. Writes use the async `RemoteEndpoint` with a small in-flight window;
socket backpressure is observed as send-future latency and exported to the Conflation Scheduler
via `LaneStats` (drives D2 degradation). A slow client blocks only its own writer thread (D3).

**Queue bounds and shed policy (D3).** Defaults: COMMAND 256 frames (overflow ⇒ protocol
violation, close `4429`), CONTROL 256, SNAPSHOT 64 (overflow ⇒ producer blocks — snapshots are
pull-paced by the Subscription Manager), DATA 128 (overflow ⇒ rejected enqueue; the Conflation
Scheduler keeps the data conflated upstream and reacts per D2/D4 — the gateway never drops a
frame it has accepted).

**Frame sizes.** Inbound max 1 MiB (container-enforced; larger ⇒ close `1009`). Outbound data
and snapshot frames are size-capped (default 256 KiB) by their producers so a snapshot chunk
cannot occupy the socket long enough to starve an ack (D1); the gateway asserts the cap.

**permessage-deflate.** Negotiated per connection; server policy: enabled by default,
`server_no_context_takeover` to bound per-connection zlib memory, compression skipped for frames
< 512 bytes (acks, pings) where CPU cost exceeds the win. Contributes to R4.

**Close codes.**

| Code | Meaning |
|------|---------|
| 1000 / 1001 | Normal close / server going away (after `BYE{DRAINING}`) |
| 1009 | Inbound frame too large |
| 4400 | Protocol violation (bad frame, message before auth) |
| 4401 | Authentication failed / token invalid |
| 4408 | Idle timeout (Session Manager initiated) |
| 4429 | Rate/queue-limit violation after typed rejects (doc 09) |

## Interactions

Session Manager (auth completion, `WELCOME`, lifecycle, resume replay enqueues on CONTROL/DATA),
Subscription Manager (subscribe/viewport dispatch), Command Router (COMMAND lane both ways),
Conflation Scheduler (sole DATA-lane producer; reads `LaneStats`), `webui-security` (JWKS),
`webui-monolith-app` (`SwpOriginFilter`, the Origin policy), `webui-observability` (lane counters).

## Failure modes

- JWKS endpoint unreachable: cached keys serve until expiry; new unknown-`kid` tokens fail closed
  (`4401`); alert on cache staleness.
- Writer send failure / socket error: connection torn down; session transitions to SUSPENDED for
  the resume window (session-manager.md).
- Decode storm from a misbehaving client: error counter → `4400` close; never affects peers.

## Performance notes

- D1: strict-priority drain; measured by `swp.frames.out{lane}` ordering tests.
- D3: all lanes bounded; `swp.writer.queue_depth{lane}` gauge.
- L4/L5: COMMAND lane bypasses all queued data; ack enqueue→socket is microseconds at p99 unless
  the socket itself is stalled.
- R3/R4: deflate policy and no per-frame allocation on the drain loop (frames pre-encoded by
  producers).

## Testing notes

- Unit: negotiation matrix (subprotocols × deflate offers), close-code table, lane priority
  property test (random enqueue interleavings ⇒ drain order invariant).
- Integration: real Jakarta WebSocket container + `tools/loadgen` client; slow-reader test
  asserting D3 isolation; oversized-frame and pre-auth-frame rejection.
- Security: Origin matrix, token-in-URL absence, `4401` timing uniformity (no oracle).
