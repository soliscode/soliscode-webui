# Session Manager

## Module

`webui-session` (depends on `webui-protocol`, `webui-security`, `webui-common`).

## Responsibility

Owns the server-side session: identity and entitlements snapshot, lifecycle from `HELLO` to
close, the resume buffer and per-subscription sequence tracking that make reconnect cheap
(L9, D4), token refresh, idle timeout, draining waves for rolling upgrades (O1), and
session-scoped rate limits (doc 09). Sessions are server-local by design — no shared session
store ([06-backend-architecture](../../system/06-backend-architecture.md), session and resume).

## Public interface

```java
public interface SessionManager extends FrameDispatcher {
  SessionHandle establish(ConnectionHandle conn, Hello hello);   // validate, WELCOME or RESUMED
  void drainAll(Duration waveWindow);                            // BYE{DRAINING} in waves (doc 11)
}

public interface SessionHandle {
  String sessionId(); Identity identity(); EntitlementsSnapshot entitlements();
  RateLimiter limiter(LimitKind kind);          // COMMANDS, SUBSCRIBES, QUERY_CONCURRENCY, ACTION_LOG
  ResumeBuffer resumeBuffer();
  void onTokenRefresh(TokenRefresh msg);        // re-validate, swap entitlements
}

public interface ResumeBuffer {
  void append(int subId, long seq, EncodedFrame frame);  // called by writer post-enqueue
  void ack(Map<Integer, Long> lastProcessedBySub);       // piggybacked on PING
  ReplayPlan plan(Map<Integer, Long> clientSeqs);        // CONTINUOUS per sub, or GAP
}
```

## Internal design

**Lifecycle.** `PENDING_HELLO → ACTIVE → SUSPENDED → ACTIVE…` with terminal `CLOSED`. On socket
loss an ACTIVE session becomes SUSPENDED and a reaper deadline is set to the resume horizon
(default 30 s, matching the buffer); subscriptions stay registered (demand held — see
subscription-manager.md linger) so a fast resume re-attaches without re-materialization. Reaper
expiry closes the session, releasing subscriptions, buffers, and limits. State transitions are
serialized per session on a virtual thread; the hot path never takes session locks.

**Resume buffer.** A per-session ring of *encoded outbound data frames* (the bytes already
produced for the wire — replay is a memcpy, not recomputation). Two caps, whichever bites first:
30 s age and 16 MB bytes (defaults; policy-configurable). Entries are `{subId, seq, frame}`;
eviction advances a per-sub low-water mark. Frames acked by the client are evicted eagerly: the
client piggybacks `lastProcessedSeq` per `sub_id` on every `PING` (doc 08), so under healthy
heartbeats the buffer holds ≈ one RTT of data, not 30 s. Only DATA/SNAPSHOT lanes are buffered;
COMMAND/CONTROL frames are request/response-correlated and not replayed.

**RESUME / RESUMED / GAP decision.** On `HELLO{resume}`:

1. Resume token unknown on this instance (different instance, evicted, expired) → fresh session,
   `WELCOME`, every prior subscription is implicitly GAP — client re-subscribes (O3).
2. Token valid → per subscription: if the buffer still holds all frames `> clientSeq` (clientSeq
   ≥ low-water mark) → `RESUMED{CONTINUOUS}` and replay in seq order on the CONTROL→DATA lanes;
   else `RESUMED{GAP}` for that subscription → client keeps stale rows rendered and re-subscribes
   (snapshot rides the SNAPSHOT lane, above data — L9).
3. A session that overflows its buffer while SUSPENDED (or under D2 exhaustion while ACTIVE)
   drops the buffer and pre-declares GAP (D4) — `swp.resume.outcome{result=gap}`.

**TOKEN_REFRESH.** Re-validates the new token exactly like `HELLO` (JWKS, `iss`/`aud`/`exp`),
swaps the entitlements snapshot atomically, and re-evaluates roles; subscriptions whose
`requiredRoles` no longer intersect are terminated with `SUBSCRIBE_REJECT{UNAUTHORIZED}`. An
expiring un-refreshed token gets `BYE{AUTH_EXPIRED}` after a short grace (doc 09).

**Idle timeout.** Policy-configurable; "idle" = no client-originated frames other than
`PING`/`PONG` for the window. Close `4408` after a warning `NOTIFICATION`, audit-logged.

**DRAINING.** `drainAll` partitions sessions into randomized waves across the wave window
(doc 11): each wave gets `BYE{DRAINING, retry_after}` with jittered `retry_after`; readiness is
already false so reconnects land on peers. Sessions that ignore the BYE are closed at drain
timeout. In-flight commands are *not* awaited — the unknown-outcome contract (command-router.md)
covers them.

**Rate limits.** Token-bucket per session per kind: commands/sec, subscribes/sec, query
concurrency (semaphore), `ACTION_LOG` batch rate/size, plus structural caps: max subscriptions,
max subscribed rows (C3 — enforced jointly with the Subscription Manager). Violations → typed
rejects; repeated violations → close `4429` (doc 09).

### Lock order (as implemented, #245)

"A → B" means B may be taken while holding A, never the reverse. Every edge below is in the code; the
order is partial, so it is written as edges rather than one chain.

```
lifecycleLock → subsLock → conflation flushLock → sendLock → table monitor → SubSink → conflation state
lifecycleLock → Materialisation.readLock        (onRefresh runs under runIfCurrent; readLock is a leaf)
DemandCoordinator → SourceRuntime → subsLock    (a refresh future completes INLINE on a host thread)
DemandCoordinator → table monitor               (scope eviction)
```

Three callouts are easy to miss, and each one closed a cycle before it was written down:

- **A view emits under its table monitor.** Every `ViewInstance`/`TreeViewInstance` operation feeds
  conflation while holding the table, so the conflation state lock is a **leaf**: nothing is called
  while it is held. Until #245 a flush delivered under it, and a delivery sends — which gave
  `table → state → sendLock`, closed by a resume (`sendLock → table` via `view.close()`) and, with
  only two threads, by a resume dropping the very subscription the timer was flushing.
- **A flush sends.** It holds the scheduler's `flushLock` across delivery, and `deregister` waits on
  that lock (so "deregistered" still means "no further delivery"). A thread that holds `sendLock` and
  must drop a subscription therefore takes `flushLock` first (`resume`); `dropSubLocked` throws if it
  does not.
- **A failed socket write closes the socket on the writing thread.** Tomcat's blocking send calls
  `doClose` on a timeout, interrupt or I/O error, which runs `@OnClose` inline — inside `sendLock`.
  `SessionManager.detach` hands that case to the retention thread, and `ResumableSession.detach`
  refuses to run under `sendLock`.

The cost, accepted: `flushLock` is per session, so a `deregister` (and the sweeps and re-SUBSCRIBE
that call it under `lifecycleLock`) waits behind ANY of that session's in-flight writes, bounded by the
container's send timeout. Before #245 a slow write held a subscription's state lock instead, which
stalled the table's ingest for every session reading it.

The checks that turn a violation into an exception at the point it is made: `requireSubsBeforeSend`,
the guard at the top of `dropSubLocked`, the entry guard in `ResumableSession.detach`, and
`ConflationScheduler.flush` refusing to run from inside its own delivery.

## Interactions

Gateway (frame dispatch in/out, close codes), Subscription Manager (subscription set ownership,
GAP fan-out, C3 accounting), Conflation Scheduler (consults buffer pressure for D2/D4), Command
Router (limiter, identity), Metadata Service (entitlements snapshot for filtered delivery),
Audit (login/resume/logout/refresh/denial events — synchronous per doc 10; a resume's row is written
after its replay, ADR-0053 as amended for #352).

## Failure modes

- Resume after instance failover: token unknown ⇒ GAP-everything ⇒ re-subscribe; never silent
  continuation (O3, L9).
- Buffer overflow: D4 gap declaration, never unbounded buffering (D3).
- Clock skew on age eviction: ring uses server monotonic time only.
- Reaper storm after LB blip: reaper work is O(sessions) on virtual threads; demand linger
  prevents materialization churn.

## Performance notes

- L9: replay is pre-encoded frames — no view recomputation; target resume < 1 s for ≤ 30 s outage.
- D3/D4: 16 MB hard cap per session bounds worst-case memory at C1 scale (500 heavy sessions ⇒
  ≤ 8 GB absolute worst case, in practice ≈ RTT-sized — monitored, see R3).
- Metrics: `swp.sessions.active/.heavy`, `swp.resume.outcome{result}`, buffer bytes/age gauges,
  limiter rejection counters, `swp.session.row_updates` (C5).

## Testing notes

- Unit: ReplayPlan truth table (acked/evicted/overflowed × per-sub), ring eviction under both
  caps, TOKEN_REFRESH entitlement narrowing.
- Integration (monolith): kill-socket/resume within horizon ⇒ CONTINUOUS byte-identical replay;
  beyond horizon ⇒ GAP; cross-instance resume ⇒ GAP (two-tier Testcontainers).
- Load: 2,500 sessions (C1) churn with drain waves; assert no thundering herd and O1 bound.
