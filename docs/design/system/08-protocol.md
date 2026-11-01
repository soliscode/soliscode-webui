# 08 — SWP: The Client/Server Protocol

## Transport and negotiation

- **Transport**: one WebSocket per client session over TLS (`wss://`). The client offers
  subprotocols `swp.v1.proto` (Protobuf, default) and `swp.v1.json`; the server selects one —
  this is the format negotiation. JSON is primarily for development/debugging and simple clients;
  both encodings carry the same logical messages.
- **Auxiliary socket** (optional, off by default): a session may open one extra data-only socket
  (subprotocol `swp.v1.proto.data` — a plain token, since `;` is not legal in
  `Sec-WebSocket-Protocol` values) so bulk data and command/control traffic don't share a TCP
  stream; enabled by server policy when justified by measurements (OQ1). Same session, same
  resume semantics — ADR-0005's "single connection" means a single session owner (the
  SharedWorker), which also owns this socket when enabled.
- Compression: `permessage-deflate` negotiated per connection; disabled for small frames.

## Frame envelope

Protobuf definitions live in the `protocol/swp/` tree — package `soliscode.swp.v1`, split into
files by message group with the envelope in `frame.proto` (single source, layout in
[modules/protocol.md](../modules/protocol.md)); TypeScript and Java are generated via Buf.
Every message is a `Frame`:

```protobuf
message Frame {
  uint64 seq        = 1;  // per-direction monotonic across the session (survives resume)
  MsgType type      = 2;
  uint32 sub_id     = 3;  // subscription/query/command stream id (0 = session scope)
  uint64 correlation= 4;  // request/response correlation (client-assigned)
  bytes  payload    = 5;  // type-specific message
}
```

`sub_id` is a client-assigned small integer identifying a subscription, query, or command stream;
it keeps data frames compact (no string ids on the hot path).

The JSON encoding (`swp.v1.json`) is a **custom envelope**, not the standard Protobuf↔JSON
mapping (which would base64-encode the `bytes` payload): the same `Frame` fields, with `payload`
carried as the type-specific message rendered as a JSON object — as in the examples below.
Canonical field names and forms for both encodings are pinned by the shared codec vector suite
([modules/protocol.md](../modules/protocol.md)), so the two codecs cannot drift. Both codecs
ignore unknown envelope and payload fields (forward compatibility, ADR-0015). Because JSON is a
dev/debugging and simple-client encoding, envelope integers (`seq`, `correlation`) are bounded to
the JS safe-integer range (2⁵³−1) in `swp.v1.json` and rejected above it; the Protobuf encoding
carries the full `uint64` range. Production hot paths use Protobuf, so this bound is not a
practical limit (one heavy session would need centuries of frames to reach it). `sub_id` is a
`uint32` and is carried as its **unsigned** value in both encodings (the JSON codec emits and
accepts the full `0…2³²−1` range), so a server that stores it in a signed integer and a client
that uses an unsigned number agree on every value.

## Message catalog

### Session control

| Type | Direction | Purpose |
|------|-----------|---------|
| `HELLO` | C→S | First frame: protocol version, access token, client info, resume token (optional), capabilities (max cadence, transferable formats) |
| `WELCOME` | S→C | Session id + resume token, negotiated parameters, server time, heartbeat interval |
| `RESUME` | C→S | Not a standalone frame — the `resume` field of `HELLO`: session token + last processed server `seq` per active `sub_id` |
| `RESUMED` | S→C | Per-subscription verdict: `CONTINUOUS` (replay follows) or `GAP` (re-subscribe needed) |
| `TOKEN_REFRESH` | C→S | New access token before expiry (doc 09) |
| `PING` / `PONG` | both | Heartbeat with timestamps (RTT + freshness measurement); missed heartbeats ⇒ disconnect detection |
| `BYE` | both | Graceful close with reason (incl. `DRAINING` for rolling upgrades, doc 11) |
| `ERROR` | S→C | Session-scoped error with code + human message |

### Subscriptions (streaming)

| Type | Direction | Purpose |
|------|-----------|---------|
| `SUBSCRIBE` | C→S | `{sub_id, view_ref or table_ref, filter, sort[], viewport{first,last,overscan}, hierarchyExpand[], hierarchy{parentKey}, cadence_ms, params{}}` — `params` (1.18) is the SCOPE, keyed by the table's declared param id; gated by `"table-params"` |
| `SUBSCRIBED` | S→C | Confirms: schema (column ids/types), `total_rows`, initial flags |
| `SUBSCRIBE_REJECT` | S→C | Code: `UNAUTHORIZED`, `UNKNOWN_TABLE`, `LIMIT_EXCEEDED`, `INVALID_FILTER`, `INVALID_HIERARCHY`, `INVALID_PARAMS`, `STALE`. Two of them are terminal for a LIVE subscription and must not be confused: `UNAUTHORIZED` is a **denial** — this session may not read what that subscription reads, and it is the one that writes a `subscription.revoked` audit event (#101) — while `STALE` means only that the server dropped the stream and the client should **re-subscribe**: the table's output schema changed under it (#45), an activation raced its commit, or a re-authorization could not determine its binding (#233) |
| `SUBSCRIBE_UPDATE` | C→S | Change filter/sort/expand without teardown. **Carries no `params`** — a re-scope is a fresh `SUBSCRIBE` (see 1.18 below) |
| `VIEWPORT` | C→S | Scroll: new window `{first,last}` |
| `SNAPSHOT` | S→C | Chunked viewport rows: `{chunk_seq, rows[], done}` — priority above deltas |
| `DELTA` | S→C | Conflated batch: `{upserts[{index,key,fields}], patches[{index,key,changed_fields}], deletes[{index,key}], moves[], total_rows, freshness_ts}` |
| `TABLE_STATUS` | S→C | Source health: `LIVE | STALE | ERROR` — drives panel staleness UX. Sent **per SUBSCRIPTION** (it rides `sub_id`), only to subscriptions reading that table, so one panel can show staleness while another shows none, and once on SUBSCRIBED so a client joining an already-unhealthy table is not left believing it is live. The `detail` field is **not populated toward clients**: it is operator-facing text written by plugin code (JDBC URLs, exception messages, paths) and this frame goes to every entitled client — the reason stays in the server log. Health is a CURRENT fact, so the server reads it at SEND time rather than carrying it through fan-out (two transitions can otherwise be delivered out of order), sends it **unretained** (nothing is buffered, and nothing is sent at all unless a socket is bound at the moment of the write — a replayed status would deliver a claim that has since expired), and **re-asserts it after a resume replay**, which is a better answer than any buffered frame could be. A report that does not move the state is not re-sent |
| `SUB_STATE` | S→C | **What this subscription is showing** (1.19, ADR-0035 §4): `{incomplete}` — the rows held are a PREFIX of the scope, because the source truncated its answer. Distinct from `TABLE_STATUS`, which is the SOURCE's health for the whole table: read-derived, subscription-addressed, so two subscriptions reading the same thing always carry the same value and two panels on two directories can differ. **Not necessarily ONE scope's** (ADR-0035 slice 5c-ii): a subscription to a VIRTUAL table has no materialisation of its own, so its value is the OR over every physical scope its pipeline reads — a truncation anywhere beneath it is a truncation of what it shows. Sent for any table something it reads materialises — which a virtual table over a pull source is, and a virtual table over push sources is not — and only when there is something to say: a push stream is told nothing, and so is a whole scope — "never told" is the default, so a frame saying nothing is wrong is not sent (a truncation that CLEARS still is). Two further reasons for silence (ADR-0035 slice 5c-i) mean the OPPOSITE of those two — **keep what you hold**, not "nothing is wrong": the scope has not been READ yet (it is open and no snapshot has landed), and the scope's state is GONE (released, or its source's runtime closed). In both, a client already holding `incomplete` is deliberately left holding it, because the alternative is clearing a truncation on the authority of a source that has not spoken. The wire cannot say "unknown": the frame carries a boolean, so that value IS the absence of a frame. No new field and no new frame — but the frames a client SEES do change: a scope released and re-opened now clears its truncation on the first read that finds it whole, where before that read was not a transition and nothing was sent. Same delivery discipline as `TABLE_STATUS` — read at send time, greet a new subscription, re-assert after a resume, never re-send a state the client already holds, never retained for replay |
| `REFRESH` | C→S | **Re-read this subscription's scope from its source, now** (1.20, ADR-0035 slice 4d). Correlated; carries NOTHING but the `sub_id` — the scope comes from the server's own accepted-subscription map, so a caller can never refresh a scope it did not open. Addressed to a subscription like `VIEWPORT`/`LOCATE` because that is where the AUTHORITY is; the WORK is scope-level, so two subscriptions on one scope share one read, one rate floor, and one set of resulting deltas |
| `REFRESHED` | S→C | The answer to one `REFRESH`, correlated, and **always sent** unless the asker is gone — a control with no answer is the failure this exists to avoid. `APPLIED` means a read completed, its diff was applied, and this subscription's pending deltas were flushed BEFORE this frame: not that the rows on screen changed (a refresh may find nothing) and nothing about paint. The refusals are answers too: `RATE_LIMITED` (the session's budget, or the per-scope floor between manual reads), `NOT_REFRESHABLE` (a push or virtual table), `NOT_READY` (no materialisation holds this scope yet — the data is already coming; note that an open scope nothing has READ is deliberately refreshable, since a manual read is exactly what it wants), `UNKNOWN_SUBSCRIPTION` (also what a caller who lost entitlement gets, since a role downgrade drops the subscription first), `SOURCE_FAILED` (the previous rows stay), `CANCELLED`. Unretained, like the other per-subscription facts |
| `UNSUBSCRIBE` | C→S | Teardown |

Row indices in `DELTA` are positions in the server-sorted view, so the client performs no
sorting; `moves` relocate rows whose sort key changed within the viewport.

**View reference.** A subscription targets a `table_ref` (a source/virtual table id) or a
`view_ref` (a server-resolved named view). A panel's leaf **view** (doc 07) has no top-level id
under the panels model, so the client subscribes by the `table_ref` of the view's bound table;
`<panelId>/<viewId>` is purely client-side workspace state and never appears on the wire. Note
"view" is overloaded across the system: the protocol `view_ref` / **View Engine** view (a
server-side projection, doc 04/06) is a different referent from a metadata **leaf view** inside a
panel, though the two coincide for a simple single-table view.

### Queries (on-demand)

`QUERY {sub_id, query_ref|table_ref, params, page_size}` → `QUERY_RESULT {chunk_seq, rows, done,
total?}` (chunked) | `QUERY_ERROR` ; `QUERY_CANCEL` from client. Bounded page size; no conflation.

**`LOCATE` → `LOCATED`** (1.12, #53) — a correlated, single-reply query addressed to a LIVE subscription's
`sub_id` (not a named query): "where is X in THIS view's current sorted order?". `LOCATE` carries a oneof —
`prefix {column, prefix, from_index, forward}` (full-table type-ahead: the first row whose primary sort
column starts with the prefix, cycling from `from_index`) or an inert, deprecated `key {key}` stub
(superseded by `RANGE`; the server replies `found=false`). `LOCATED {found, index, key}` echoes the frame
`correlation` with the row's position in the sorted order, or `found=false` when unanswerable (non-string /
non-sort column, tree view) or no match — the client then keeps its loaded-window behavior. The server
answers from the view's order index (`OrderStatisticTree`, O(log n)); match semantics are **case-sensitive on
the raw field value** (what the index sorts by), so the client matches the same way. Gated by
`Welcome.capabilities` containing `"locate"` so a `1.12` client never sends `LOCATE` to a `1.11` server.

**`Subscribe.params`** (1.18, ADR-0035, #184) — the **scope** a subscription is for: the values that say
*which data exists*, as opposed to `filter`, which narrows data that already does. Keyed by the table's
declared param `id` and carried as `FieldValue`, so a pid stays an int64 rather than becoming the string a
filter clause would have made of it. Gated by `Welcome.capabilities` containing `"table-params"`.

**The gate is load-bearing in a way the others are not.** proto3 *discards* an unknown field, so a
params-carrying `SUBSCRIBE` to a server that predates 1.18 is not rejected — it is served the table
**unscoped**, which for a scoped table means another directory's files, silently, with nothing anywhere
reporting it. `"locate"` and `"range"` gate a feature that would otherwise be unavailable; this one gates a
wrong answer.

**`SUBSCRIBE_UPDATE` deliberately carries no `params`.** A re-scope is a fresh `SUBSCRIBE`, for three
reasons that compound: the record view already re-subscribes rather than updating, because a filter update
produces no fresh `SUBSCRIBED` echo and that echo is the only signal separating *loading* from *not-found*;
a proto3 map has no presence, so "absent" and "empty" are the same bytes; and `SUBSCRIBE_UPDATE` is
full-state, with the client filling unspecified dimensions from a remembered spec — so a `params` field
there would silently re-scope a live subscription to nothing on the next sort change.

**`RANGE` → `RANGED`** (1.14, #53 slice 2) — a correlated, single-reply query on a LIVE subscription's
`sub_id` for the **key set of a contiguous selection range** between two row-key anchors in THIS view's
current sorted order. Used when a Shift range's anchor has scrolled out of the client's loaded window:
`RANGE {anchor_key, target_key}` → `RANGED {resolved, keys, truncated, span_count}` returns the keys in
`[min, max]` inclusive of the two anchors' indices (resolved via the `OrderStatisticTree`). The keys are
drift-safe — the client folds them into its row-key-keyed selection, so later `DELTA` reorders don't
invalidate it. `resolved=false` when an anchor key is no longer in the view (deleted/filtered) → the client
single-selects the target. A span exceeding the server's bound (a `span_count` cap **and** a byte budget) is
`truncated` with `keys` omitted — the client does **not** silently partial-select; it keeps a single-select
and surfaces `span_count` in a notice. Gated by `Welcome.capabilities` containing `"range"`.

### Commands

`COMMAND {sub_id, command_ref, correlation, params, group_id?}` →
`COMMAND_ACK {correlation, server_ts}` → `COMMAND_RESULT {correlation, payload}` |
`COMMAND_REJECT {correlation, code, message, field_errors[]}` | `COMMAND_TIMEOUT {correlation}`.
Commands ride the highest-priority lane (D1); `field_errors` map to form fields.

**1.16 addition — server-supplied action parameters (ADR-0029 §7, #148).**
`ACTION_PARAMS_GET {action, table_ref, selection_keys[], metadata_version, metadata_etag, deadline_ms}` →
`ACTION_PARAMS {defaults<param,FieldValue>, options<param,ListValue>, error?}`. Correlated on the
**control sub 0** — unlike LOCATE/RANGE it addresses no subscription — and **one-shot**, fired when a
parameter form or a dropdown *opens*, never on render and never re-fired on edit.

`action` is the **scope-qualified action id** (`view:panel.blotter/grid#cancel-order`): an action
`name` is unique only within its scope, and the scope KIND is part of the id because a view action and
a row action can share a panel id, a view id and a name. Selection **keys**, not rows — the server
holds the rows, and the client's copy can be a tick stale.

**Gated by the `Welcome.capabilities` string `"action-params"`**, which a server advertises only when
it has something to service the request with. A server that does not advertise it makes
`optionsFromServer` / `defaultsFromServer` **inert** — the form opens on its static defaults, the
dropdown shows its declared enum — rather than failing: a capability the peer never claimed is a
deployment fact, not a failure. That is the one place the fail-closed rule below does **not** apply.

Everything else IS fail-closed, per surface: a request that is refused or times out means a form does
not open and a dropdown renders disabled with the error. `error` carries a stable code plus a message
(`ACTION_PARAMS_UNKNOWN_ACTION` | `STALE_METADATA` | `UNAVAILABLE` | `TOO_MANY_KEYS` | `FAILED` |
`NOT_PARAMETERIZED` | `DEADLINE_EXCEEDED` | `SOURCE_UNAVAILABLE` | `NOT_SERVICED` | `INVALID` |
`RATE_LIMITED`), and
**`error` wins**: proto3 maps cannot live in a `oneof`, so a reply could structurally carry both, and a
receiver that painted defaults first would show values a failing servicer never vouched for. An
**empty** option list is a valid answer meaning "no choices in this context" — disabled, not errored.

**1.17 addition — the caller's deadline, and the codes §8 routing needs (ADR-0029 §8, #148).**
`deadline_ms` is how long the *client* will wait. It exists because the server answers through a
servicer that is **plugin code of unbounded duration**: a client past its deadline has closed the form
it was opening, so running a plugin for it buys nothing. The server measures it from when *it* started
work — the only clock either end can read — which is conservative in the safe direction. Absent (`0`)
is the pre-1.17 behaviour, so an older client is not made unserviceable by a field it never heard of.

The routing codes are distinct because the causes are distinct operator problems, and one code covering
several of them is a code a client cannot act on:

| Code | Means |
|---|---|
| `NOT_PARAMETERIZED` | the action is real but targets something other than a command, so it has no parameter schema to answer about. Reserved out of `UNKNOWN_ACTION`, which already means both "absent" and "hidden by entitlement" |
| `DEADLINE_EXCEEDED` | the caller's own `deadline_ms` passed before a servicer could run |
| `SOURCE_UNAVAILABLE` | the target command's source is not running, restarting, or not the leader |
| `NOT_SERVICED` | the deployment services action parameters; the plugin serving *this* action's source does not implement the action SPI |
| `INVALID` | the plugin answered something its own command's parameter schema rejects, or an option list past what any control can show |
| `RATE_LIMITED` | more `ACTION_PARAMS_GET`s per second than a session is allowed. Checked before the metadata filter, since that is the cost it bounds |

`table_ref` is client-supplied and reaches a plugin that reads rows under it, so it is checked twice:
the session must be entitled to subscribe to it, **and** — for a view- or row-scoped action — it must
be the table of the view that *declares* the action. Both failures answer `UNKNOWN_ACTION`, because a
distinct code would prove the table is real. A global or panel action is declared against no view, so
only the entitlement check applies. An **absent** `table_ref` is legal only with an empty selection: a
view action opening a dropdown over no selection reads nothing, while selection keys with no table
would reach a plugin with rows to look up and nothing saying where — and both checks short-circuit on
an empty table, so that combination would otherwise pass unchecked.

The plugin's answer is validated against the target command's own `ParamValidator`s before it reaches
the client — **every default and every option value**, not just their parameter names — because an
option the command would reject is a dropdown whose every choice fails on submit.

The server resolves `action` against the **entitlement-filtered** definition, so an action the
principal's roles hide answers `UNKNOWN_ACTION`, never "forbidden" — a distinct code is exactly what
would prove it exists. `table_ref` is client-supplied and is authorized with the same check a
SUBSCRIBE makes, failing the same way for the same reason.

**1.11 additions (#67).** `FieldValue` gains a `list_value` arm (`ListValue { repeated FieldValue values }`)
— the carrier for a `list` command param/result; the carrier is recursive/heterogeneous on the wire, but
command-param validation enforces a one-dimensional, homogeneous list of scalars (row/grid/column carriers
stay scalar-only). `Command.group_id` is an optional client-generated batch-correlation id shared by the N
submissions of one bulk `per-row` fan-out, so they audit as ONE user action (absent/blank ⇒ ungrouped); it
is an audit hint only — never routing/auth/idempotency. Both are additive: an old client/server won't crash
on `list_value` or `group_id` — it drops/ignores the unknown field (ADR-0015), so actual list-param use is
gated by metadata delivered from a `1.11+` server.

### Metadata, notifications, audit, workspace

| Type | Direction | Purpose |
|------|-----------|---------|
| `METADATA_GET` / `METADATA` | C→S / S→C | Fetch Application Definition (by id, version optional); ETag-style caching |
| `METADATA_UPDATE` | S→C | Push: new active version summary + diff hints |
| `NOTIFICATION` | S→C | `{id, severity, title, body, event_class, ts, actions[]}` |
| `ACTION_PARAMS_GET` / `ACTION_PARAMS` | C→S / S→C | Correlated one-shot query for an action's parameter defaults + option lists, on control sub 0; gated by the `"action-params"` capability (1.16, ADR-0029 §7, #148) |
| `NOTIFICATION_GAP` | S→C | Push: this session's notification mailbox overflowed — live delivery lost ≥1 notification; the client heals via `NOTIFICATIONS_GET` (1.15, #51) |
| `NOTIFICATIONS_GET` / `NOTIFICATIONS` | C→S / S→C | Correlated recent-notification-history query (`{limit}` → `{notifications[]}`): panel backfill on connect/reconnect and gap healing (1.15, #51) |
| `ACTION_LOG` | C→S | Batched user-action audit events (doc 10); lowest priority lane |
| `CLIENT_METRICS` | C→S | Batched client telemetry |
| `WS_GET/WS_PUT/WS_LIST/...` | C→S | Owner-scoped resource CRUD (request/response via `correlation`): workspaces, settings, and **user color themes** (ADR-0017) — a `resource` kind selects the repository. A request succeeds with a `WS_RESULT` echoing its `correlation`; it FAILS with a **correlated `ERROR`** (same `correlation`) — the resource protocol's failure channel, so a caller fails fast rather than mistaking a refusal for an empty result (#96). |

**Notification recovery** (1.15, #51) — notifications are at-least-once toward connected sessions, but
live delivery has two bounded loss windows: the per-session mailbox drops on overflow (a slow client;
observable, counted — notification-service.md), and fan-out **skips detached sessions** (same
skip-and-refetch discipline as `METADATA_UPDATE`, so a resume window buffers no notification frames).
Both heal through the same path. Wire shapes (notification.proto; MsgType numbers in the 60-79
notifications block):

- **`MSG_TYPE_NOTIFICATION_GAP = 71`**, payload `NotificationGap { uint64 dropped = 1 }` — S→C push:
  this session's mailbox lost ≥1 live notification. Sent **once per overflow episode**, out-of-band
  (never through the droppable mailbox, and never inline on the producer's `raise()` thread — it is
  dispatched as its own one-shot task on the delivery executor, so a wedged socket can't backpressure
  fan-out). An episode ends when the mailbox fully drains **or** when the server answers a
  `NOTIFICATIONS_GET` from the session, whichever comes first; drops after that start a new episode and
  a new gap frame — so under sustained overload the signal rate is bounded at one gap per heal
  round-trip, and visibility (not delivery) is the guarantee. Because the gap frame bypasses the
  mailbox it may arrive **before** still-queued live notifications — harmless: the client's reaction is
  an idempotent, id-deduped fetch. `dropped` is the session's cumulative drop count (diagnostic only).
- **`MSG_TYPE_NOTIFICATIONS_GET = 72`**, payload `NotificationsGet { uint32 limit = 1 }` →
  **`MSG_TYPE_NOTIFICATIONS = 73`**, payload `Notifications { repeated Notification notifications = 1 }`
  — correlated single-reply query for the caller's recent notification history (newest first,
  server-capped `limit`, entitlement-scoped: audience `ALL` + the session's roles + its subject —
  notification-service.md §Persistence). The client worker issues it **once per session establishment**
  (both fresh `WELCOME` and honoured `RESUMED` — detached-window loss makes resumed sessions heal too)
  and again on each `NOTIFICATION_GAP`; the store merges by `id` (dedupe), so healing is idempotent.
  Backfilled notifications are panel-only — no toast/sound replay (notification-center.md).
- **Compatibility gating is two-way** (ADR-0015 rolling interop). Client→server: `Welcome.capabilities`
  containing `"notification-recovery"` gates `NOTIFICATIONS_GET`, so a `1.15` client never sends it to
  an older server (fail closed, same pattern as `"locate"`/`"range"`). Server→client: the **unsolicited**
  `NOTIFICATION_GAP` push is sent only to sessions whose `HELLO.proto.minor >= 15` — an older client's
  codec rejects an unknown `MsgType`, so the server must never push one at it. (`NOTIFICATIONS` needs no
  extra gate: it is only ever a correlated reply to a client that asked.)
- **Session-audience notifications are not healable.** History persists non-session audiences only
  (notification-service.md); a dropped `Session`-audience notification is counted and contributes to the
  gap signal but cannot be backfilled — session-audience is for ephemera (drain/idle warnings) whose
  value does not outlive the moment. Anything durable must use a user/role/all audience.

## Example exchange (JSON encoding)

The `swp.v1.json` payload uses the proto3 JSON mapping: enums render as their value
name (`SORT_DIR_ASC`, `COLUMN_TYPE_STRING`), `uint64`s as strings, and a `Row.fields`
value as its typed `FieldValue` (`{"decimalValue":"187.42"}`). `freshnessTs` is epoch
**microseconds**. The shared codec vectors (`protocol/swp/vectors/codec`) are the
canonical, pinned forms; the snippets below are illustrative.

```json
// C→S
{ "seq": 1, "type": "HELLO", "payload": { "proto": { "major": 1, "minor": 1 }, "token": "eyJ...",
  "client": { "app": "market-app", "ver": "1.4.0" } } }
{ "seq": 2, "type": "SUBSCRIBE", "subId": 7, "payload": {
  "tableRef": "table.quotes",
  "sort": [{ "column": "symbol", "dir": "SORT_DIR_ASC" }],
  "viewport": { "first": 0, "last": 49, "overscan": 10 }, "cadenceMs": 100 } }

// S→C
{ "seq": 1, "type": "WELCOME", "payload": { "sessionId": "s-9f2", "resumeToken": "r-...",
  "heartbeatMs": 5000, "serverTs": "1765532000123" } }
{ "seq": 2, "type": "SUBSCRIBED", "subId": 7, "payload": { "totalRows": "3120",
  "schema": [{ "id": "symbol", "type": "COLUMN_TYPE_STRING" },
             { "id": "bid", "type": "COLUMN_TYPE_DECIMAL" }] } }
{ "seq": 3, "type": "SNAPSHOT", "subId": 7, "payload": { "done": true,
  "rows": [{ "key": "AAPL",
    "fields": { "symbol": { "stringValue": "AAPL" }, "bid": { "decimalValue": "187.42" } } }],
  "totalRows": "3120" } }
{ "seq": 4, "type": "DELTA", "subId": 7, "payload": {
  "patches": [{ "key": "AAPL", "fields": { "bid": { "decimalValue": "187.44" } } }],
  "totalRows": "3120", "freshnessTs": "1765532000180000" } }
```

Command lifecycle:

```json
{ "seq": 9, "type": "COMMAND", "subId": 12, "correlation": 41, "payload": {
  "command": "cmd.submit-order",
  "params": { "symbol": "AAPL", "side": "BUY", "qty": 100, "limitPrice": "187.40" } } }
{ "seq": 88, "type": "COMMAND_ACK",    "correlation": 41, "payload": { "serverTs": 1765532001005 } }
{ "seq": 95, "type": "COMMAND_RESULT", "correlation": 41, "payload": { "orderId": "O-12345" } }
```

## Sequencing, resume, gap detection

- Server `seq` is **session-scoped** monotonic: it continues across reconnects within a session,
  so resume-buffer frames replay with their original `seq` (no re-encoding, session-manager.md).
  The client tracks the highest `seq` seen **per `sub_id`** (data) and overall (control) — a
  high-water mark, not a contiguous one — acked piggyback on `PING`. Client `seq` is likewise
  session-scoped per direction.

  **The stream is not required to be contiguous, and the resume verdict does not read it as if it
  were.** An unretained frame (`TABLE_STATUS`) takes a `seq` and is never buffered, so it cannot be
  replayed if the socket dies as it is written; a hole is therefore an ordinary outcome rather than
  evidence of loss. What decides CONTINUOUS vs GAP is whether the client's ack is at or above the
  resume buffer's **eviction watermark** for that stream — the question "is everything the client
  missed still held?", which is the one the buffer can actually answer.
- On reconnect: `HELLO{resume}` → server checks the session's resume buffer →
  `RESUMED{CONTINUOUS}` + replay of buffered frames, or `RESUMED{GAP}` per subscription → the
  client keeps stale data rendered (marked stale), re-subscribes, and swaps in the fresh snapshot.
- Heartbeat `PING/PONG` every 5 s carries send/receive timestamps: drives RTT metrics, clock-skew
  estimation (A12), and fast disconnect detection (2 missed = suspect, mark stale; socket error =
  immediate).

## Flow control

- Client advertises `cadence_ms` per subscription (server clamps to policy); server conflates to
  it (doc 06). The server monitors socket backpressure (writer queue depth / WebSocket
  bufferedAmount equivalent) and degrades per D2.
- The client never needs to flow-control commands (low rate by nature) but the server enforces
  per-session command rate limits (doc 09).

## Versioning and compatibility (ADR-0015)

- Protocol version negotiated in `HELLO` (`major.minor`). Servers support current and previous
  minor within a major. New optional fields = minor bump (Protobuf-safe); semantic/breaking
  changes = major bump with dual-version support through one release cycle (enables rolling
  upgrades, O1/O4).
- Unknown message types: receiver responds `ERROR{UNSUPPORTED_TYPE}` without closing; unknown
  payload fields are ignored (Protobuf default).
- **What `HELLO` refuses (#319).** Only a protocol **major** this server does not speak (today: any
  major but `SwpProtocol.VERSION_MAJOR`). The server answers `ERROR{UNSUPPORTED_VERSION}` with a
  message naming the client's version and its own major
  (`unsupported protocol version 2.0: this server speaks protocol 1`), then closes with
  `CLOSE_PROTOCOL` and the fixed reason `unsupported protocol version`. The server's minor is not
  sent: nothing tells a client the server's full protocol version today, before or after
  authentication, and a pre-authentication message is held to doc 09's bar. Anyone can already learn
  the major by probing (a supported major is answered by authentication), so naming it discloses
  nothing new.
  - A different **minor** is not refused, in either direction. The current and previous minor are
    supported (above); an older one is served best-effort, by the version gates keyed on its
    `HELLO.proto.minor`. A newer client's request the server does not know gets
    `ERROR{UNSUPPORTED_TYPE}` (above), and the client gates its optional requests on the `WELCOME`
    capabilities.
  - A different **release** version (`HELLO.client.ver`) is not refused, and the server does not
    compare it. Builds that speak the same protocol interoperate by design (ADR-0015 versions the
    release and the protocol independently), and a rolling upgrade has mixed releases live.
  - **Stable across majors**, so that the refusal can be understood from either side of a major
    bump: the `Frame` envelope, `HELLO.proto` (`ProtocolVersion`), the `ERROR` message, and the
    refusal close reasons. A client recognises the refusal by the `ERROR` or, failing that, by the
    close reason alone (the close code is shared with other refusals). This narrows what a major
    bump may break; it is recorded as an amendment to
    [ADR-0015](../decisions/adr-0015-versioning-and-compatibility.md#amendment-2026-11-01-the-handshake-refusal-is-stable-across-majors-319).
  - The client treats the refusal as a connection failure, not a transient drop: it reports it on
    the connection status, and a pending metadata request fails with that message instead of
    waiting out its timeout: the worker fails the requests queued for the refused attempt
    ([connection](../components/frontend/connection.md), §Failure modes).
    It keeps reconnecting with its backoff, so a server rolled back to a compatible version is
    picked up without a reload.
