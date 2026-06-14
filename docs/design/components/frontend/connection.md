# Connection Layer

**Package**: `@soliscode/connection` (SWP types and codec imported from `@soliscode/protocol`).

## Responsibility

Owns the single WebSocket per client and everything on it: SWP encode/decode, sequencing,
reconnect/resume, heartbeats, freshness tracking, token custody, and fan-out of decoded messages
to all top-level windows. Presents the same `ConnectionClient` API to window code regardless of
host environment (SharedWorker, leader-window fallback, Electron/OpenFin main process).

## Public interface

```ts
// Window side — the only API panels/data layer ever see.
interface ConnectionClient {
  start(opts: { windowId: string }): Promise<SessionInfo>;
  subscribe(spec: SubscribeSpec): SubscriptionChannel;     // allocates sub_id
  updateSubscription(subId: number, patch: SubscribeUpdate): void;
  setViewport(subId: number, first: number, last: number): void;
  unsubscribe(subId: number): void;
  query(spec: QuerySpec): AsyncIterable<QueryChunk>;
  command(ref: string, params: unknown): CommandHandle;    // see data-layer CommandTracker
  request<T>(type: WsRequestType, payload: unknown): Promise<T>; // WS_GET/WS_PUT/... via correlation
  log(events: ActionLogEvent[]): void;                     // batched ACTION_LOG / CLIENT_METRICS
  onStatus(cb: (s: ConnectionStatus) => void): Unsubscribe;
  getAuthState(): Promise<AuthState>;                      // identity/roles; never the raw token
}

interface SubscriptionChannel {
  readonly subId: number;
  onSnapshot(cb: (chunk: SnapshotChunk) => void): void;    // decoded, transferable buffers
  onDelta(cb: (delta: DecodedDelta) => void): void;
  onStatus(cb: (s: SubStatus) => void): void;              // LIVE | STALE{ageMs} | GAP_RECOVERING | ERROR
}

// Host side — implemented per container; the worker logic is host-agnostic.
interface ConnectionHost {
  openSocket(url: string, subprotocols: string[]): SwpSocket;
  attachWindow(port: HostPort, windowId: string): void;    // MessagePort or IPC adapter
  tokenStore: TokenStore;                                  // custody lives host-side
  now(): number;
}
```

## Internal design

**Worker lifecycle.** The SharedWorker (one per origin/browser profile) is spawned by the first
window that loads the app shell. Each window connects with `new SharedWorker(url).port` and sends
`REGISTER {windowId}`; the worker keeps `windowId → MessagePort` and a `subId → windowId`
subscription registry. Ports send `PING` keep-alives; a port silent past the window-death timeout
is deregistered and its subscriptions sent `UNSUBSCRIBE`. When the last port closes, the worker
sends `BYE`, persists the resume token, and lets the browser reap it.

**Codec placement.** Protobuf (or JSON, per negotiation) encode/decode runs entirely in the
worker thread — never on window main threads (L3). Inward, the worker speaks a thin
structured-clone message protocol: decoded deltas as typed structures, no double-encoding.

**ArrayBuffer transferables.** Binary viewport row payloads (`SNAPSHOT` chunks, large `DELTA`
batches) are decoded into compact typed structures backed by `ArrayBuffer`s and posted with a
transfer list, not cloned. This is safe because each `sub_id` belongs to exactly one window (the
registry enforces it); nothing is shared after transfer. Small control messages use plain clone.

**Outbound batching.** Outbound frames are micro-batched on a 5–10 ms timer per priority class:
`VIEWPORT` messages per `sub_id` coalesce to the latest window (scroll storms send one frame),
`ACTION_LOG`/`CLIENT_METRICS` accumulate into ≤ 1 batch/s on the lowest-priority lane, while
`COMMAND` frames flush immediately (D1).

**Reconnect + resume.** Exponential backoff from 250 ms (×2, jittered, cap 15 s). On socket loss
the worker pushes `DISCONNECTED` to all windows immediately (panels overlay stale within 500 ms —
L9) and marks every subscription `STALE`. Reconnect sends `HELLO` carrying the resume token and
last processed server `seq` per active `sub_id`; per the `RESUMED` verdict each subscription is
either `CONTINUOUS` (replay applies transparently) or `GAP` (worker re-sends `SUBSCRIBE`, window
keeps stale rows rendered until the fresh `SNAPSHOT` swaps in).

**Freshness/staleness tracker.** Per `sub_id` the worker records the latest `freshness_ts` from
`DELTA` frames and `TABLE_STATUS`; `PING/PONG` timestamps give RTT and clock-skew estimates
(A12). Two missed heartbeats ⇒ suspect ⇒ all subs marked stale; socket error ⇒ immediate. Status
transitions push to owning windows; the tracker also feeds `client.freshness` metrics.

**Token custody and refresh.** Access/refresh tokens live only in the host's `TokenStore`
(worker memory; main process for containers) — never in `localStorage` or page JS (doc 09).
The worker runs the OIDC refresh ahead of `exp`, sends `TOKEN_REFRESH`, and answers window
`getAuthState()` with identity/roles only. On `BYE{AUTH_EXPIRED}` it attempts silent re-auth,
else broadcasts `AUTH_REQUIRED` and windows show the login UI.

**Fallback: `navigator.locks` leader election (ADR-0005).** When SharedWorker is unavailable,
every window runs the same host logic behind a leader-election shim:

```
states: IDLE → ELECTING → LEADER | FOLLOWER ; LEADER → DRAINING → IDLE
ELECTING: navigator.locks.request('swp-leader', {mode:'exclusive'}) — first grant wins.
LEADER:   owns the socket; runs full ConnectionHost; re-broadcasts decoded messages and
          accepts requests via BroadcastChannel('swp-bus'); periodically broadcasts the
          resume token + per-sub seq watermarks so followers can take over.
FOLLOWER: ConnectionClient proxies over BroadcastChannel; keeps the pending lock request open.
takeover: leader death (tab close/crash) releases the lock → a waiting follower's request is
          granted → ELECTING→LEADER → reconnect with the cached resume token → RESUMED per sub
          (GAP subs re-snapshot). Graceful close: leader sends LEADER_DRAINING, finishes
          flushing, releases the lock.
```

Transferables are unavailable over `BroadcastChannel` (clone only) — an accepted fallback cost.
The `ConnectionClient` API is identical either way.

**Electron/OpenFin variant.** The identical host logic runs in the Electron main process /
OpenFin provider; `HostPort` is an IPC adapter (`MessagePortMain` / InterApplicationBus) instead
of a `MessagePort`. Token custody moves to the main process (doc 09); no leader election needed.

## Interactions

- **Sends**: `HELLO`, `TOKEN_REFRESH`, `SUBSCRIBE`, `SUBSCRIBE_UPDATE`, `VIEWPORT`,
  `UNSUBSCRIBE`, `QUERY*`, `COMMAND`, `WS_*`, `ACTION_LOG`, `CLIENT_METRICS`, `PING`, `BYE`.
- **Receives**: everything S→C; routes by `sub_id`/`correlation` to the owning window's port.
- **Hosts**: the **panel-linking context bus core** (worker-side: channel registry, per-type
  retention, echo/loop suppression, cross-window fan-out like the window registry — never on the
  wire, panel-linking.md), exposed as a proxy since only this package may touch the SharedWorker
  (modules/README.md).
- **Consumers**: `@soliscode/data` (PanelStore feeds, CommandTracker, link-bus proxy for consume
  translation), `@soliscode/app-shell` (metadata, workspace, auth state, link-bus emit),
  `@soliscode/layout` (window registry sync, link control).

## Failure modes

- Socket loss / UI-server failure: backoff reconnect, possibly to another instance (O3); stale
  signaling per L9; `RESUMED{GAP}` or resume-buffer overflow (D4) ⇒ re-snapshot, never silence.
- Window crash: port death timeout cleans subscriptions; leader crash handled by lock takeover.
- Auth expiry mid-session: silent refresh → `TOKEN_REFRESH`; failure ⇒ `AUTH_REQUIRED` broadcast.
- Decode error / unknown type: respond `ERROR{UNSUPPORTED_TYPE}`, log, keep session (ADR-0015).

## Performance notes

L9 (resume < 1 s, stale overlay < 500 ms), L3 (decode off main thread), L1 budget (worker fan-out
share of 25 ms), R1 (transferables avoid payload copies), R4 (outbound batching, compact subIds).
Emits `client.ws.reconnects`, `client.resume_duration`, `client.apply_latency` inputs.

## Testing notes

Host logic is DOM-free: unit-test against a fake `SwpSocket` (scripted frame sequences for
resume/gap/backoff). Leader-election state machine tested with simulated lock grants and channel
partitions. Playwright multi-tab tests cover SharedWorker fan-out, leader takeover (kill leader
tab), and transferable integrity. Cross-version protocol tests per Q3.
