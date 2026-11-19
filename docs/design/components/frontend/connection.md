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

**Reconnect + resume.** Exponential backoff from 250 ms (×2, capped at 5 s, no jitter:
`RECONNECT_MAX_MS`). On socket loss the worker pushes `DISCONNECTED` to all windows immediately
(panels overlay stale within 500 ms — L9) and marks every subscription `STALE`. Reconnect sends `HELLO` carrying the resume token and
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
          granted → ELECTING→LEADER → announce, collect re-attach state, THEN reconnect with the
          cached resume token (the ordered sequence under "Takeover re-attach" below) → RESUMED
          per sub (GAP subs re-snapshot). Graceful close: leader sends LEADER_DRAINING, finishes
          flushing, releases the lock.
```

Transferables are unavailable over `BroadcastChannel` (clone only) — an accepted fallback cost.
The `ConnectionClient` API is identical either way.

### Fallback details (elaborated 2026-08-04, #58 item 3)

**HostPort seam.** The worker host logic (`runConnectionWorker`) is port-shape-agnostic: it types
its per-window ports as a structural `HostPort` (`postMessage`, `onmessage`, `start`) that a real
`MessagePort` satisfies unchanged. The leader window runs the *same* `runConnectionWorker` against
a synthetic scope: its own client attaches over a local `MessageChannel` (keeps transferables
locally), and each follower window appears as one synthetic `HostPort` that bridges to
`BroadcastChannel('swp-bus')`. The panel-linking bus core therefore runs in the leader host with
identical semantics — worker/leader parity is a test obligation, not a second implementation.

**Envelope and epoch fencing.** Every bus message is `{v, epoch, from, to, msg}` where
`from`/`to` are per-load window bus keys; follower→leader traffic targets the *concrete*
`leaderKey` from the last accepted announcement (never a bare `'leader'` alias). The epoch is a
**persisted fencing token**: on accession, while holding the lock, the leader reads
`localStorage['swp.leader.epoch']`, takes `stored + 1`, and writes it back — only the lock holder
ever writes, so the counter is monotonic even for a fresh window that never saw an announcement
(if storage is unavailable, fall back to `lastSeenEpoch + 1`; `{epoch, leaderKey}` matching below
still fences). The epoch is not a secret. Every party drops leader-originated traffic unless BOTH
`epoch` and `from` match the current `{epoch, leaderKey}`, and drops any message with a stale
epoch — a deposed leader cannot ghost-drive followers. Control messages (not port traffic):
`LEADER_ANNOUNCE{epoch, leaderKey}` (on accession and in reply to `WHO_IS_LEADER`),
`LEADER_DRAINING{epoch}`, `FOLLOWER_PING{from}` (see liveness below), and `STATE_SNAPSHOT{epoch,
sessionId, resumeToken, tokens, lastSeqBySub, capabilities, heartbeatMs, authState}` (periodic +
on-change, leader→all, the takeover seed).

**Host state seam.** `runConnectionWorker` grows two options for this: `initialState?:
HostSnapshot` (seed session id, resume token, per-sub watermarks, token set + scheduled refresh,
negotiated heartbeat/capabilities, auth state) and `onStateChange?: (s: HostSnapshot) => void`
(the leader shim publishes `STATE_SNAPSHOT` from it). The snapshot's token set **omits
`idToken`** deliberately (minimum custody): it is only ever used as a logout `id_token_hint`,
which the logout flow already omits, so a successor loses nothing. The SharedWorker entry passes
neither option. A
takeover with **no cached snapshot** (first leader died before ever publishing): OIDC mode fails
closed — no tokens means `AUTH_REQUIRED` is broadcast and the user logs in again; dev mode starts
a fresh session (the replayed `start` supplies the dev token); either way subscriptions arrive by
the normal subscribe path and re-snapshot — stale-then-swap, never silence.

**Takeover re-attach (ordered, loss-free).** A new leader seeds its host from the cached
`STATE_SNAPSHOT`, announces, and — critically — **collects re-attach state BEFORE connecting**:

1. Accession: take epoch, `LEADER_ANNOUNCE{epoch, leaderKey}`.
2. Every window's client (the leader's own included) replays on the new epoch: `start`, then per
   live subscription `subscribe{reattach: true}` carrying the client-retained **effective** spec
   (initial spec merged with every sort/expand/filter update and the latest viewport) and the
   highest stream seq that window **applied** (`lastSeq` — the successor max-merges it into its
   watermarks before `HELLO`, so resume never re-delivers frames the UI already consumed, even
   when the cached snapshot's watermarks lag by up to a publication interval), then its
   `linkJoin`s, closed by an explicit **`reattachDone`** end-of-replay marker.
3. The leader holds the socket closed for a short re-attach window (bounded, ~300 ms, ended early
   when every bus key seen alive in the last liveness interval has delivered its `reattachDone` —
   the `start` alone is no proof the replay's tail arrived over an async channel), binding
   `subPorts`/link members as replays arrive.
4. Only then `HELLO` with the cached resume token + watermarks. A sub the `RESUMED` verdict marks
   CONTINUOUS whose re-attach is already bound needs no wire frame (routing-bind only, replay
   flows immediately — nothing was dropped because every bound route predates the socket); a GAP
   or unknown sub follows the normal subscribe path (fresh SNAPSHOT, existing resnapshot flow).
5. A **late** re-attach — arriving after `HELLO` was sent — must NOT bind-only even if the
   verdict said CONTINUOUS: its replay window already passed, so the host treats it as GAP and
   re-subscribes (fail-safe re-snapshot, never silent loss).

In-flight correlated requests (metadata/WS_*/locate/range) are failed **client-side** on the
epoch change (the dead leader cannot run its `failAll*` paths): each resolves its degraded
default or rejects fast. In-flight commands surface `commandDisconnected` — the connection never
retries a command (D1).

A command with a param the worker cannot encode (no known `CommandValue` tag: a raw value, `null`,
or a list holding one) is never sent: the worker answers at once with a `commandReject` (code
`CLIENT_UNENCODABLE`, naming the param) before registering a route, rather than leaving the caller
to wait out its deadline (#321). A correctly tagged value with a wrong payload is not caught here;
the typed callers cannot build one.

**The metadata hold (ADR-0055 D11).** Each port is held from `teardown`, from a metadata-update push,
and from attach, until it posts `modelAdopted`. A held port's `command` is answered at once with a
`commandReject` (code `METADATA_REFRESHING`) before any route is registered, so no COMMAND built on a
model the window has not re-adopted reaches the server. Port messages are ordered, which is what makes
the lift exact.

**Follower liveness.** The SharedWorker path learns of window death from `portClosing`
(`pagehide`) — a crash leaks only until the browser reaps the port. Synthetic bus ports have no
such backstop, so followers send `FOLLOWER_PING` every 5 s; the leader detaches a synthetic port
silent for 3 intervals via a shared detach path that does BOTH cleanups: `UNSUBSCRIBE` every sub
the port owns (freeing server resources) and `linkBus.removePort` + window-binding removal. The
same detach path serves `portClosing` in fallback mode.

**Availability and selection.** Host selection at startup: `SharedWorker` present → primary path;
else if `navigator.locks` + `BroadcastChannel` are present (Web Locks requires a secure context)
→ leader fallback; else → **solo mode**: the window runs the leader host with no bus (a
degenerate leader — everything works, nothing is shared across windows). Note `BroadcastChannel`
is scoped by origin *and* storage partition: a same-origin iframe embedded third-party sits in a
different partition and will run solo — accepted (the app is a top-level document).

**Token custody in fallback.** SharedWorker custody ("tokens never in page JS") cannot hold when
every window is a potential socket owner: the leader necessarily holds tokens in a window realm,
and takeover requires the successor to hold them too, so the token set rides `STATE_SNAPSHOT`.
In fallback mode, **all same-origin (and same-partition) app JavaScript is part of the token
trust boundary** — `BroadcastChannel` is a same-origin transport, not a confidentiality boundary.
This is an accepted, documented degradation of doc 09's custody posture **scoped to fallback
mode** (no SharedWorker available); the primary path is unchanged, and doc 09 carries the
matching exception. Mitigations: tokens stay out of `localStorage`/`sessionStorage` (memory
only, per window; the persisted epoch is not a secret), and the snapshot carries the minimum
custody set (access + refresh + resume tokens).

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
  (modules/README.md); and the **cross-window message seams** (layout-manager.md §Cross-window
  move v1/v2): `windowSend` (point-to-point by the reverse windowId→port index, first-claim-wins
  identity confirmed via `windowBound`) and `windowBroadcast` (fan to every other window) — both
  opaque-payload, client-only, no SWP frame, identical over the SharedWorker and leader-fallback
  hosts.
- **Consumers**: `@soliscode/data` (PanelStore feeds, CommandTracker, link-bus proxy for consume
  translation), `@soliscode/app-shell` (metadata, workspace, auth state, link-bus emit),
  `@soliscode/layout` (window registry sync, link control).

## Failure modes

- Socket loss / UI-server failure: backoff reconnect, possibly to another instance (O3); stale
  signaling per L9; `RESUMED{GAP}` or resume-buffer overflow (D4) ⇒ re-snapshot, never silence.
- Window crash: port death timeout cleans subscriptions; leader crash handled by lock takeover.
- Auth expiry mid-session: silent refresh → `TOKEN_REFRESH`; failure ⇒ `AUTH_REQUIRED` broadcast.
- Decode error / unknown type: respond `ERROR{UNSUPPORTED_TYPE}`, log, keep session (ADR-0015).
- **A connection that cannot come up says why (#319).** The connection status carries
  `failure: { kind, message }`, set by the attempt that failed. Two kinds:
  - `refused`: the server refused the `HELLO`'s protocol major (doc 08 §Versioning), recognised by
    `ERROR{UNSUPPORTED_VERSION}` or, if that cannot be decoded, by the close reason
    `unsupported protocol version`. The message names the client's protocol version and the
    server's major.
  - `unreachable`: the socket failed without ever opening (an `error` or `close` before `open`, or a
    constructor that throws). The browser does not say why, and the causes look alike from here: no
    server at the URL, a proxy refusing the upgrade, or a CSP `connect-src` that does not allow it.
    For a SharedWorker that is the policy the worker script was served with. Its violation is
    logged, if at all, in the worker's own console, which the page's DevTools does not show. The
    message names the URL and these causes.

  **The socket is torn down on its first `error` or `close`, whichever comes first.** In Chromium a
  CSP-blocked socket fires `error` and never `close` (probed in a page and a SharedWorker: still no
  `close` after 20 s, `readyState` 3). A worker that tore down only on `close` sat at `connecting`
  for good and never retried. The teardown runs once per socket: a later event of the same socket, or
  of one already replaced, does nothing.

  **Lifecycle.** A failure is replaced by the next attempt's failure, of either kind, and stays on
  the `connecting` of each retry (otherwise the retry would erase the reason). An attempt that opens
  and then closes for another reason (`service unavailable`, `malformed HELLO`) clears an earlier
  `unreachable`, which the open disproves, and leaves an earlier `refused` standing, since it is no
  evidence either way. A socket the worker closes itself (logout, `forceReconnect`) is no failure,
  even when it had not yet opened and its events arrive after a new `start`. A failure is cleared by
  a `WELCOME` or `RESUMED`, and by `forgetSession` (logout, expiry). It is not part of
  `HostSnapshot`, so a leader-fallback successor starts with none; a follower window gets the
  leader's status, `failure` included. The status's `failure` is for display only: no window acts on
  it, because a status cannot say whether its failure is new (it is carried on every retry and
  replayed to a window that attaches).

  **What fails because of it.** The worker decides, because only it knows which attempt failed and
  which requests were waiting for it. When an attempt is `refused`, the worker fails every metadata
  request still queued for the handshake at that moment (a `metadataFailed` message to its window,
  carrying the failure's message), and removes it from the queue, so the shell reports the version
  instead of a metadata timeout. A request made afterwards waits for the next attempt (at most 5 s),
  so a stale failure never fails it: the server may have been fixed since. A request already sent on
  a socket that later dropped is not queued but in flight (`metadataPorts`); it is not swept, and
  waits out its timeout. On `unreachable` nothing fails early (the server may simply not be up yet):
  the request waits out its timeout, and the window's timeout error then carries the status's
  failure message. The shells show the message in that boot error, and as the status line's
  tooltip.

  Backoff reconnect continues for both kinds.

## Performance notes

L9 (resume < 1 s, stale overlay < 500 ms), L3 (decode off main thread), L1 budget (worker fan-out
share of 25 ms), R1 (transferables avoid payload copies), R4 (outbound batching, compact subIds).
Emits `client.ws.reconnects`, `client.resume_duration`, `client.apply_latency` inputs.

## Testing notes

Host logic is DOM-free: unit-test against a fake `SwpSocket` (scripted frame sequences for
resume/gap/backoff). Leader-election state machine tested with simulated lock grants and channel
partitions. Playwright multi-tab tests cover SharedWorker fan-out, leader takeover (kill leader
tab), and transferable integrity. Cross-version protocol tests per Q3.
